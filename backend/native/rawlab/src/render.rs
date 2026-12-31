use crate::decode::Sensor;

pub struct View<'a> {
    pub s: &'a Sensor,
    pub width: usize,
    pub height: usize,
    step: usize,
    four: Option<Four>,
    xt: Option<Box<[XPhase; 36]>>,
    sample_xt: Option<Box<[SamplePhase; 36]>>,
    headroom: [f32; 3],
    fine_limit: f32,
    local: Option<Box<MixedLight>>,
    gains: [f32; 3],
    color: [[f32; 3]; 3],
    curve: Box<[u8; 16384]>,
}

// Two X-Trans periods per axis average over the CFA. Inspect all cells,
// including partial edges, so the sparse histogram cannot miss small lights.
fn at_noise_floor(s: &Sensor, white: f32) -> bool {
    let [x, y, w, h] = s.area;
    let limit = s.black + white / 4096.;
    for j in (0..h).step_by(12) {
        let rows = 12.min(h - j);
        for i in (0..w).step_by(12) {
            let cols = 12.min(w - i);
            let mut sum = 0u32;
            for k in 0..rows {
                let start = (y + j + k) * s.w + x + i;
                sum += s.pixels[start..start + cols]
                    .iter()
                    .map(|&p| p as u32)
                    .sum::<u32>();
            }
            if sum as f32 > limit * (rows * cols) as f32 {
                return false;
            }
        }
    }
    true
}

impl<'a> View<'a> {
    pub fn new(s: &'a Sensor) -> Self {
        Self::with_step(s, s.display_step())
    }
    pub(crate) fn native(s: &'a Sensor) -> Self {
        Self::with_step(s, 1)
    }
    fn with_step(s: &'a Sensor, step: usize) -> Self {
        let [x, y, w, h] = s.area;
        let (mut width, mut height) = (w.div_ceil(step), h.div_ceil(step));
        if matches!(s.flip, 5..=8) {
            std::mem::swap(&mut width, &mut height)
        }
        let mut v = Self {
            s,
            width,
            height,
            step,
            four: Four::new(s),
            xt: if step == 1 { XPhase::plan(s) } else { None },
            sample_xt: s.xtrans.map(|c| SamplePhase::plan(c, s.w, step == 2)),
            headroom: [65535.; 3],
            fine_limit: 0.,
            local: None,
            gains: [1.; 3],
            color: [[0.; 3]; 3],
            curve: Box::new([0; 16384]),
        };
        // Sample the active area on a grid. Only cameras without usable
        // white balance metadata need a preliminary pass.
        let pitch = s.sample_pitch();
        let mut wb = s.wb;
        if v.four.is_some() {
            wb = [1.; 3]
        }
        // Strong mixed/artificial light can put a legitimate as-shot
        // level just below 1/4 (red) or above 5 (blue). Reject corrupt
        // values before taking ratios, but keep these camera readings.
        if wb.iter().any(|v| !v.is_finite() || *v <= 0.)
            || !(0.2..6.).contains(&(wb[0] / wb[1]))
            || !(0.2..6.).contains(&(wb[2] / wb[1]))
        {
            wb = v.estimate_gains(pitch);
        }
        v.gains = wb.map(|g| g / wb[1]);
        for c in 0..3 {
            for i in 0..3 {
                v.color[c][i] = if v.four.is_some() {
                    (c == i) as u8 as f32
                } else {
                    s.matrix[c * 3 + i] * wb[i] / wb[1]
                }
            }
        }
        // Limit balanced sensor values before the camera matrix. Otherwise
        // one saturated channel can push the whole frame into the shadows.
        let white = (s.white() - s.black).max(1.);
        if v.four.is_none() {
            let low = wb.iter().copied().fold(f32::INFINITY, f32::min);
            v.headroom = wb.map(|gain| white * low / gain);
        }
        // A fixed bin size in sensor units biases dark 10/12 bit captures.
        // Use the available range after white balance for every camera.
        v.fine_limit = 0.04 * v.headroom[1].min(white);
        let bins = 8192. / v.headroom[1].min(white);
        let mut hist = [[0u32; 8192]; 3];
        for j in (y..y + h).step_by(pitch) {
            for i in (x..x + w).step_by(pitch) {
                let p = v.clip(v.raw(i, j).map(|a| (a - s.black).max(0.)));
                for (c, row) in hist.iter_mut().enumerate() {
                    row[((dot(p, v.color[c]) * bins) as usize).min(8191)] += 1;
                }
            }
        }
        let tail = w.div_ceil(pitch) * h.div_ceil(pitch) / 100;
        let mut top = 32;
        for row in &hist {
            let mut high = 0;
            for i in (33..8192).rev() {
                high += row[i] as usize;
                if high > tail {
                    top = top.max(i);
                    break;
                }
            }
        }
        if s.channels == 1
            && v.four.is_none()
            && s.xtrans.is_none()
            && s.wb[1] > 0.
            && v.gains[0] > 1.1
            // Limit the residual correction to warm light. In daylight,
            // bright coloured surfaces are too easily mistaken for white.
            && v.gains[2] > v.gains[0]
            && s.colors != [1; 4]
        {
            v.refine_neutrals(pitch * 2, top as f32 / bins);
        }
        // A daylight matrix with a large tungsten blue gain can
        // drive the complementary channel below zero. Ease the matrix
        // toward the balanced sensor basis, preserving the neutral axis.
        if s.channels == 1 && v.four.is_none() && v.gains[2] > 2.6 && v.gains[0] < 1.6 {
            let mix = ((v.gains[2] - 2.6) * 0.24).min(0.24);
            for (c, row) in v.color.iter_mut().enumerate() {
                for (k, value) in row.iter_mut().enumerate() {
                    let target = if k == c { v.gains[k] } else { 0. };
                    *value += (target - *value) * mix;
                }
            }
        }
        if s.channels == 1
            && v.four.is_none()
            && s.colors != [1; 4]
            && hist[1][..512].iter().sum::<u32>() as usize >= tail * 60
        {
            v.local = MixedLight::estimate(s, v.gains, white);
        }
        // Do not turn read noise into coloured light when even the
        // brightest percentile falls below the exposure histogram floor.
        if top == 32 && s.xtrans.is_some() && at_noise_floor(s, white) {
            top = 8192;
        }
        let scale = 16383. * bins / top as f32;
        for row in &mut v.color {
            for k in row {
                *k *= scale
            }
        }
        for (i, b) in v.curve.iter_mut().enumerate() {
            let f = i as f32 / 16383.;
            let gamma = if f < 0.018 {
                4.5 * f
            } else {
                1.099 * f.powf(0.45) - 0.099
            };
            *b = (gamma * 255. + 0.5) as u8;
        }
        v
    }
    // Only trust near-white highlights that agree on one residual cast.
    // Reject saturated channels, deep shadows and mixed illuminants.
    fn refine_neutrals(&mut self, pitch: usize, top: f32) {
        let s = self.s;
        let [x, y, w, h] = s.area;
        let mut sum = [0.; 2];
        let mut sq = [0.; 2];
        let mut n = 0.;
        // Average four Bayer cells before measuring the cast. A single
        // coloured photosite is too noisy to serve as a neutral sample.
        let Some(red) = s.colors.iter().position(|&c| c == 0) else {
            return;
        };
        let Some(blue) = s.colors.iter().position(|&c| c == 2) else {
            return;
        };
        if w < 4 || h < 4 || top < 128. {
            return;
        }
        for j in ((y + 1) & !1..y + h - 3).step_by(pitch) {
            for i in ((x + 1) & !1..x + w - 3).step_by(pitch) {
                let start = j * s.w + i;
                let mean = |phase: usize| {
                    let k = start + (phase / 2) * s.w + (phase % 2);
                    let p = &s.pixels;
                    (p[k] as u32
                        + p[k + 2] as u32
                        + p[k + 2 * s.w] as u32
                        + p[k + 2 * s.w + 2] as u32) as f32
                        * 0.25
                        - s.black
                };
                let v = [mean(red), 0.5 * (mean(red ^ 1) + mean(red ^ 2)), mean(blue)];
                if v[1] < (top * 0.7).max(32.) || (0..3).any(|c| v[c] >= self.headroom[c] * 0.95) {
                    continue;
                }
                let diff = [
                    self.gains[0] * v[0] / v[1] - 1.,
                    self.gains[2] * v[2] / v[1] - 1.,
                ];
                if diff.iter().any(|d| d.abs() > 0.12) {
                    continue;
                }
                for c in 0..2 {
                    sum[c] += diff[c];
                    sq[c] += diff[c] * diff[c];
                }
                n += 1.;
            }
        }
        if n < 40. || (0..2).any(|c| sq[c] / n - (sum[c] / n).powi(2) > 0.0016) {
            return;
        }
        let bias = sum.map(|x| x / n);
        if bias.iter().all(|d| d.abs() < 0.025) || bias.iter().any(|d| d.abs() > 0.09) {
            return;
        }
        for (c, d) in [0, 2].into_iter().zip(bias) {
            let correction = 1. / (1. + (d * 0.6).clamp(-0.05, 0.05));
            self.gains[c] *= correction;
            self.headroom[c] /= correction;
            for row in &mut self.color {
                row[c] *= correction;
            }
        }
    }
    // Unknown illuminant: ignore clipped samples. A camera daylight prior
    // rejects strongly coloured objects before a shades-of-gray estimate.
    fn estimate_gains(&self, pitch: usize) -> [f32; 3] {
        let s = self.s;
        let [x, y, w, h] = s.area;
        let prior = include_str!("daylight.tsv").lines().find_map(|line| {
            let (name, levels) = line.split_once('\t')?;
            if name != s.name {
                return None;
            }
            let (r, b) = levels.split_once(' ')?;
            Some([r.parse::<f32>().ok()?, 1., b.parse::<f32>().ok()?])
        });
        let mut sums = [0.; 3];
        let mut total = [0.; 3];
        let mut energy = [0.; 3];
        let limit = (s.white() - s.black) * 0.96;
        for j in (y..y + h).step_by(pitch) {
            for i in (x..x + w).step_by(pitch) {
                let values = self.raw(i, j).map(|v| (v - s.black).max(0.));
                for k in 0..3 {
                    total[k] += values[k];
                }
                if let Some([r, _, b]) = prior {
                    let [red, g, blue] = values;
                    if red.max(g).max(blue) >= limit
                        || red * r < g * 0.5
                        || red * r > g * 2.
                        || blue * b < g * 0.4
                        || blue * b > g * 2.
                    {
                        continue;
                    }
                }
                for k in 0..3 {
                    sums[k] += values[k];
                    energy[k] += values[k].powi(6);
                }
            }
        }
        // Without a measured WB, a nearly black frame has too little
        // signal for channel ratios. Use the camera's daylight prior.
        let count = w.div_ceil(pitch) * h.div_ceil(pitch);
        // A black-clipped, noise-dominated mosaic drives all gray-world
        // gains towards one. Only use this low-light prior when neither
        // metadata nor the embedded preview supplied a usable balance.
        if s.name == "ILCE-7SM2" && total[1] < count as f32 * limit * 0.002 {
            return Sensor::A7S2_LOW_LIGHT;
        }
        if let Some(daylight) = prior {
            if total[1] < count as f32 * limit * 0.001 {
                return daylight;
            }
        }
        // When the whole-frame estimate already agrees with daylight,
        // retain it instead of giving specular highlights extra weight.
        let gray = [total[1] / total[0].max(1.), 1., total[1] / total[2].max(1.)];
        if prior.is_some_and(|p| [0, 2].iter().all(|&i| (gray[i] / p[i] - 1.).abs() < 0.1)) {
            return gray;
        }
        let gain = |k: usize| {
            let mean = sums[1] / sums[k].max(1.);
            if let Some(daylight) = prior {
                if sums[k] < 1. {
                    return daylight[k];
                }
                let bright = (energy[1] / energy[k].max(1.)).powf(1. / 6.);
                (0.25 * mean + 0.75 * bright).clamp(daylight[k] * 0.5, daylight[k] * 2.5)
            } else {
                mean
            }
        };
        [gain(0).clamp(0.7, 3.8), 1., gain(2).clamp(0.65, 3.5)]
    }
    #[inline(always)]
    fn clip(&self, values: [f32; 3]) -> [f32; 3] {
        std::array::from_fn(|k| values[k].min(self.headroom[k]))
    }
    #[inline(always)]
    fn raw(&self, x: usize, y: usize) -> [f32; 3] {
        let s = self.s;
        let index = y * s.w + x;
        let a = &s.pixels;
        if let Some(f) = &self.four {
            return f.pixel(s, x, y);
        }
        if s.colors == [1; 4] {
            return [a[index] as f32; 3];
        }
        if s.channels == 3 {
            if let Some(rgb) = s.jxl_average(x, y) {
                return rgb;
            }
            if self.step == 2 && x + 1 < s.w && y + 1 < s.h {
                let first = index * 3;
                let last = first + s.w * 3;
                return std::array::from_fn(|c| {
                    (a[first + c] as u32
                        + a[first + 3 + c] as u32
                        + a[last + c] as u32
                        + a[last + 3 + c] as u32) as f32
                        * 0.25
                });
            }
            return [
                a[index * 3] as f32,
                a[index * 3 + 1] as f32,
                a[index * 3 + 2] as f32,
            ];
        }
        if let Some(ref xt) = s.xtrans {
            if let Some(plans) = &self.sample_xt {
                if x >= 2 && y >= 2 && x + 3 < s.w && y + 3 < s.h {
                    let phase = &plans[y % 6 * 6 + x % 6];
                    let src = &a[index - 2 * s.w - 2..];
                    let sum = |k: usize| {
                        phase.sites[k]
                            .iter()
                            .map(|&(i, w)| src[i as usize] as u32 * w)
                            .sum::<u32>() as f32
                    };
                    if self.step == 1 {
                        // A scaled strip uses the original 5x5 weighted interpolation.
                        // Sum only missing colours, retaining the measured centre.
                        return std::array::from_fn(|k| {
                            if k == phase.cell[0] {
                                a[index] as f32
                            } else {
                                sum(k) / phase.scale[k]
                            }
                        });
                    }
                    let low: [f32; 3] = std::array::from_fn(|k| sum(k) * phase.scale[k]);
                    // Align chroma and luma with the centre of the same 2x2
                    // footprint. Return the mean balanced residual as luma.
                    let mut detail = 0.;
                    for (&k, offset) in phase.cell.iter().zip([0, 1, s.w, s.w + 1]) {
                        detail += (a[index + offset] as f32 - low[k]) * self.gains[k];
                    }
                    return std::array::from_fn(|c| low[c] + (0.263 * detail) / self.gains[c]);
                }
            }
            let mut sum = [0; 3];
            let mut weight = [0; 3];
            for j in y.saturating_sub(2)..=(y + 2).min(s.h - 1) {
                for i in x.saturating_sub(2)..=(x + 2).min(s.w - 1) {
                    let k = xt[(j % 6) * 6 + i % 6];
                    let factor = (3 - j.abs_diff(y)) * (3 - i.abs_diff(x));
                    sum[k] += factor * a[j * s.w + i] as usize;
                    weight[k] += factor
                }
            }
            let k = xt[(y % 6) * 6 + x % 6];
            sum[k] = a[index] as usize;
            weight[k] = 1;
            return std::array::from_fn(|c| sum[c] as f32 / weight[c].max(1) as f32);
        }
        // A half-size Bayer pixel integrates both greens in a single cell.
        if self.step == 2 && x + 1 < s.w && y + 1 < s.h {
            let mut rgb = [0.; 3];
            let t = (y % 2) * 2 + x % 2;
            for (k, i) in [index, index + 1, index + s.w, index + s.w + 1]
                .into_iter()
                .enumerate()
            {
                rgb[s.colors[t ^ k]] += a[i] as f32;
            }
            rgb[1] *= 0.5;
            return rgb;
        }
        if self.step == 1 && x >= 6 && y >= 6 && x + 6 < s.w && y + 6 < s.h {
            return self.bayer(x, y, |dx, dy, k| {
                self.green_pair((y + dy - 3) * s.w + x + dx - 3, k)
            });
        }
        let left = if x == 0 { 1 } else { x - 1 };
        let right = if x + 1 == s.w { x - 1 } else { x + 1 };
        let top = if y == 0 { 1 } else { y - 1 };
        let bottom = if y + 1 == s.h { y - 1 } else { y + 1 };
        let hor = a[y * s.w + left] as f32 + a[y * s.w + right] as f32;
        let ver = a[top * s.w + x] as f32 + a[bottom * s.w + x] as f32;
        let c = a[index] as f32;
        let t = (y % 2) * 2 + x % 2;
        match s.colors[t] {
            1 => {
                if s.colors[t ^ 1] == 0 {
                    [hor * 0.5, c, ver * 0.5]
                } else {
                    [ver * 0.5, c, hor * 0.5]
                }
            }
            k => {
                let corner = (a[top * s.w + left] as f32
                    + a[top * s.w + right] as f32
                    + a[bottom * s.w + left] as f32
                    + a[bottom * s.w + right] as f32)
                    * 0.25;
                let g = (hor + ver) * 0.25;
                if k == 0 {
                    [c, g, corner]
                } else {
                    [corner, g, c]
                }
            }
        }
    }
    // Hamilton-Adams green estimates. Work in balanced camera space so
    // derivatives have the same scale. Blend by inverse squared gradient.
    #[inline(always)]
    fn green(&self, i: usize, k: usize) -> f32 {
        let p = |j: usize| self.s.pixels[j] as f32;
        let axis = |d: usize| {
            let a = p(i - d);
            let b = p(i + d);
            let lap = (2. * p(i) - p(i - 2 * d) - p(i + 2 * d)) * self.gains[k];
            // Include adjacent gradients to distinguish an edge from
            // an accidental two-sample match on a high-frequency texture.
            // Attenuate small, noise-sensitive second differences.
            let fine = lap.clamp(-self.fine_limit, self.fine_limit);
            let g = (a + b) * 0.5 + lap * 0.2 - fine * 0.0625;
            let outer = (2. * a - p(i - 3 * d) - b).abs() + (2. * b - a - p(i + 3 * d)).abs();
            let near = ((p(i) - p(i - 2 * d)).abs() + (p(i) - p(i + 2 * d)).abs()) * self.gains[k];
            (g, (a - b).abs() + lap.abs() + outer + near)
        };
        let (h, dh) = axis(1);
        let (v, dv) = axis(self.s.w);
        let dh = dh * dh + 0.01;
        let dv = dv * dv + 0.01;
        h + (v - h) * dh / (dh + dv)
    }
    // Four same-colour sites at stride two. Keep the scalar operation
    // order, including the rounding before the final division.
    #[cfg(target_arch = "aarch64")]
    #[inline(always)]
    fn green_four(&self, i: usize, k: usize, out: &mut [[f32; 2]; 4]) {
        use std::arch::aarch64::*;
        let pitch = self.s.w;
        // Every interleaved load reads eight u16s at most three rows
        // either side. Check the entire footprint before using pointers.
        assert!(i >= 3 * pitch && i + 3 * pitch + 8 <= self.s.pixels.len());
        unsafe {
            let p = |j| vcvtq_f32_u32(vmovl_u16(vld2_u16(self.s.pixels.as_ptr().add(j)).0));
            let center = p(i);
            let gain = vdupq_n_f32(self.gains[k]);
            let axis = |d: usize| {
                let a = p(i - d);
                let b = p(i + d);
                let l = p(i - 2 * d);
                let r = p(i + 2 * d);
                let lap = vmulq_f32(vsubq_f32(vsubq_f32(vaddq_f32(center, center), l), r), gain);
                let fine = vminq_f32(
                    vmaxq_f32(lap, vdupq_n_f32(-self.fine_limit)),
                    vdupq_n_f32(self.fine_limit),
                );
                let g = vsubq_f32(
                    vaddq_f32(vmulq_n_f32(vaddq_f32(a, b), 0.5), vmulq_n_f32(lap, 0.2)),
                    vmulq_n_f32(fine, 0.0625),
                );
                let outer = vaddq_f32(
                    vabdq_f32(vsubq_f32(vaddq_f32(a, a), p(i - 3 * d)), b),
                    vabdq_f32(vsubq_f32(vaddq_f32(b, b), a), p(i + 3 * d)),
                );
                let near = vmulq_f32(vaddq_f32(vabdq_f32(center, l), vabdq_f32(center, r)), gain);
                let score = vaddq_f32(
                    vaddq_f32(vaddq_f32(vabdq_f32(a, b), vabsq_f32(lap)), outer),
                    near,
                );
                (g, vaddq_f32(vmulq_f32(score, score), vdupq_n_f32(0.01)))
            };
            let (h, dh) = axis(1);
            let (v, dv) = axis(pitch);
            let g = vaddq_f32(
                h,
                vdivq_f32(vmulq_f32(vsubq_f32(v, h), dh), vaddq_f32(dh, dv)),
            );
            let difference = vsubq_f32(vmulq_f32(center, gain), g);
            vst2q_f32(out.as_mut_ptr().cast(), float32x4x2_t(g, difference));
        }
    }

    #[inline(always)]
    fn green_pair(&self, i: usize, k: usize) -> [f32; 2] {
        let g = self.green(i, k);
        [g, self.s.pixels[i] as f32 * self.gains[k] - g]
    }
    #[inline(always)]
    fn bayer(
        &self,
        x: usize,
        y: usize,
        pair: impl Fn(usize, usize, usize) -> [f32; 2],
    ) -> [f32; 3] {
        let s = self.s;
        let w = s.w;
        let i = y * w + x;
        let c = s.pixels[i] as f32;
        let t = 2 * (y & 1) + (x & 1);
        let k = s.colors[t];
        // Interpolate R-G and B-G on their own lattices.
        // The two nearest samples attenuate genuine chromatic detail.
        // For strong chroma transitions add the outer taps from the same
        // colour lattice. Keep the linear average for low SNR residuals.
        let res = |dx, dy, ch| pair(dx, dy, ch)[1];
        let correction = |slope: f32, outer: f32| {
            if slope.abs() < self.fine_limit * 2. {
                0.
            } else {
                outer * 0.13
            }
        };
        if k == 1 {
            let h = s.colors[t ^ 1];
            let v = 2 - h;
            let (l, r, t, b) = (res(2, 3, h), res(4, 3, h), res(3, 2, v), res(3, 4, v));
            let a = (c + 0.5 * (l + r) + correction(l - r, l + r - (res(0, 3, h) + res(6, 3, h))))
                / self.gains[h];
            let b = (c + 0.5 * (t + b) + correction(t - b, t + b - (res(3, 0, v) + res(3, 6, v))))
                / self.gains[v];
            if h == 0 {
                [a, c, b]
            } else {
                [b, c, a]
            }
        } else {
            let g = pair(3, 3, k)[0];
            let other = 2 - k;
            let r = |x, y| res(x, y, other);
            let (nw, ne, sw, se) = (r(2, 2), r(4, 2), r(2, 4), r(4, 4));
            let diag = nw + ne + sw + se;
            let dx = correction(
                (nw - ne + sw - se) * 0.5,
                diag - (r(0, 2) + r(6, 2) + r(0, 4) + r(6, 4)),
            );
            let dy = correction(
                (nw - sw + ne - se) * 0.5,
                diag - (r(2, 0) + r(2, 6) + r(4, 0) + r(4, 6)),
            );
            let opposite = (g + diag * 0.25 + 0.5 * (dx + dy)) / self.gains[other];
            if k == 0 {
                [c, g, opposite]
            } else {
                [opposite, g, c]
            }
        }
    }
    #[inline(always)]
    fn rgb(&self, raw: [f32; 3], x: usize, y: usize) -> [u8; 3] {
        let mut raw = raw.map(|c| (c - self.s.black).max(0.));
        if let Some(grid) = &self.local {
            let d = grid.at(x - self.s.area[0], y - self.s.area[1]);
            raw[0] /= 1. + d;
            raw[2] /= 1. - d;
        }
        let raw = self.clip(raw);
        self.color
            .map(|coeff| self.curve[(dot(raw, coeff) as u16).min(16383) as usize])
    }
    // Start each group at an R/B site. Four adjacent pairs share the
    // same CFA phase, so all stencils can be evaluated at stride two.
    #[cfg(target_arch = "aarch64")]
    #[inline(always)]
    fn bayer_eight(&self, x: usize, y: usize, i: usize, rows: &[Vec<[f32; 2]>; 7]) -> [[u8; 3]; 8] {
        use std::arch::aarch64::*;
        let k = self.s.colors[2 * (y & 1) + (x & 1)];
        let other = 2 - k;
        let index = y * self.s.w + x;
        let src = &self.s.pixels[index..index + 8];
        // Every SIMD load uses a checked slice. Keep the same operation
        // order as bayer() to preserve the transfer-curve index.
        unsafe {
            let load = |dx, dy: usize| {
                let j = (i + dx) / 2;
                vld2q_f32(rows[dy][j..j + 4].as_ptr().cast())
            };
            let r = |dx, dy| load(dx, dy).1;
            let add = vaddq_f32;
            let sub = vsubq_f32;
            let half = |v| vmulq_n_f32(v, 0.5);
            let adjust = |a, b, outer| {
                let mask = vcgeq_f32(vabdq_f32(a, b), vdupq_n_f32(2. * self.fine_limit));
                vbslq_f32(mask, vmulq_n_f32(outer, 0.13), vdupq_n_f32(0.))
            };
            let (nw, ne, sw, se) = (r(2, 2), r(4, 2), r(2, 4), r(4, 4));
            let sum4 = |a, b, c, d| add(add(add(a, b), c), d);
            let diag = sum4(nw, ne, sw, se);
            let dx = adjust(
                half(add(sub(nw, ne), sw)),
                half(se),
                sub(diag, sum4(r(0, 2), r(6, 2), r(0, 4), r(6, 4))),
            );
            let dy = adjust(
                half(add(sub(nw, sw), ne)),
                half(se),
                sub(diag, sum4(r(2, 0), r(2, 6), r(4, 0), r(4, 6))),
            );
            let p = vld2_u16(src.as_ptr());
            let expand = |v| vcvtq_f32_u32(vmovl_u16(v));
            let a = load(3, 3);
            let gain = vdupq_n_f32(self.gains[other]);
            let opp = vdivq_f32(add(add(a.0, half(half(diag))), half(add(dx, dy))), gain);
            let g = expand(p.1);
            let interp = |l, r, t, b, gain| {
                let sum = add(l, r);
                vdivq_f32(
                    add(add(g, half(sum)), adjust(l, r, sub(sum, add(t, b)))),
                    gain,
                )
            };
            let h = interp(a.1, r(5, 3), r(1, 3), r(7, 3), vdupq_n_f32(self.gains[k]));
            let v = interp(ne, se, r(4, 0), r(4, 6), gain);
            let convert = |a, g, b, offset: usize| {
                let rgb = if k == 0 { [a, g, b] } else { [b, g, a] };
                let mut raw = rgb.map(|channel| {
                    vmaxq_f32(sub(channel, vdupq_n_f32(self.s.black)), vdupq_n_f32(0.))
                });
                if let Some(grid) = &self.local {
                    let dx = x - self.s.area[0] + offset;
                    let dy = y - self.s.area[1];
                    let cast: [f32; 4] = std::array::from_fn(|u| grid.at(dx + 2 * u, dy));
                    let d = vld1q_f32(cast.as_ptr());
                    let one = vdupq_n_f32(1.);
                    raw[0] = vdivq_f32(raw[0], add(one, d));
                    raw[2] = vdivq_f32(raw[2], sub(one, d));
                }
                let [red, green, blue] =
                    [0, 1, 2].map(|c| vminq_f32(raw[c], vdupq_n_f32(self.headroom[c])));
                self.color.map(|[r, g, b]| {
                    let val = add(
                        add(vmulq_n_f32(red, r), vmulq_n_f32(green, g)),
                        vmulq_n_f32(blue, b),
                    );
                    let code = vminq_u32(vcvtq_u32_f32(val), vdupq_n_u32(16383));
                    let mut idx = [0u32; 4];
                    vst1q_u32(idx.as_mut_ptr(), code);
                    idx.map(|i| self.curve[i as usize])
                })
            };
            let pairs = [convert(expand(p.0), a.0, opp, 0), convert(h, g, v, 1)];
            std::array::from_fn(|j| std::array::from_fn(|c| pairs[j % 2][c][j / 2]))
        }
    }

    // Traverse in sensor order even for portrait images. Each stripe needs
    // seven half-width rows of green estimates and colour differences. Outer pixels retain
    // the reflected bilinear fallback used by the scalar sampler.
    fn bayer_rows(&self, first: usize, out: &mut [u8]) {
        let s = self.s;
        let width = self.width;
        let n = out.len() / (width * 3);
        let transpose = matches!(s.flip, 5..=8);
        let reverse = matches!(s.flip, 2 | 3 | 6 | 7);
        let bottom = matches!(s.flip, 3 | 4 | 7 | 8);
        let v = if bottom {
            self.height - first - n
        } else {
            first
        };
        let (left, top, cols, rows) = if transpose {
            (s.area[0] + v, s.area[1], n, width)
        } else {
            (s.area[0], s.area[1] + v, width, n)
        };
        // One red or blue site per horizontal pair. Use its adjacent
        // spare slot to cache the residual without growing the row.
        let fill = |y: usize, g: &mut [[f32; 2]]| {
            if y < 3 || y + 3 >= s.h {
                return;
            }
            let t = (y & 1) * 2;
            let phase = usize::from(s.colors[t] == 1);
            let k = s.colors[t + phase];
            let start = left.saturating_sub(3).max(3);
            let end = (left + cols + 3).min(s.w.saturating_sub(3));
            let mut x = start + ((start ^ phase) & 1);
            #[cfg(target_arch = "aarch64")]
            while x + 7 < end {
                let offset = (x + 3 - left) / 2;
                self.green_four(
                    y * s.w + x,
                    k,
                    (&mut g[offset..offset + 4]).try_into().unwrap(),
                );
                x += 8;
            }
            while x < end {
                g[(x + 3 - left) / 2] = self.green_pair(y * s.w + x, k);
                x += 2;
            }
        };
        let mut green: [Vec<[f32; 2]>; 7] =
            std::array::from_fn(|_| vec![[0.; 2]; (cols + 6).div_ceil(2)]);
        for (k, row) in green[..6].iter_mut().enumerate() {
            fill((top + k).saturating_sub(3), row);
        }
        for j in 0..rows {
            let y = top + j;
            fill(y + 3, &mut green[6]);
            let mut i = 0;
            while i < cols {
                let x = left + i;
                #[cfg(target_arch = "aarch64")]
                if i + 8 <= cols
                    && x >= 6
                    && x + 13 < s.w
                    && y >= 6
                    && y + 6 < s.h
                    && s.colors[2 * (y & 1) + (x & 1)] != 1
                {
                    let rgb = self.bayer_eight(x, y, i, &green);
                    if transpose {
                        let col = if reverse { width - 1 - j } else { j };
                        for (k, p) in rgb.iter().enumerate() {
                            let row = if bottom { n - 1 - i - k } else { i + k };
                            let off = 3 * (row * width + col);
                            out[off..off + 3].copy_from_slice(p);
                        }
                        i += 8;
                        continue;
                    }
                    let row = if bottom { n - 1 - j } else { j };
                    let col = if reverse { width - i - 8 } else { i };
                    let off = 3 * (row * width + col);
                    let dst = &mut out[off..off + 24];
                    if reverse {
                        for (p, v) in dst.chunks_exact_mut(3).zip(rgb.iter().rev()) {
                            p.copy_from_slice(v)
                        }
                    } else {
                        dst.copy_from_slice(rgb.as_flattened())
                    }
                    i += 8;
                    continue;
                }
                let raw = if x >= 6 && x + 6 < s.w && y >= 6 && y + 6 < s.h {
                    self.bayer(x, y, |dx, dy, _| green[dy][(i + dx) / 2])
                } else {
                    self.raw(x, y)
                };
                let (a, b) = if transpose { (j, i) } else { (i, j) };
                let col = if reverse { width - 1 - a } else { a };
                let row = if bottom { n - 1 - b } else { b };
                let offset = (row * width + col) * 3;
                out[offset..offset + 3].copy_from_slice(&self.rgb(raw, x, y));
                i += 1;
            }
            green.rotate_left(1);
        }
    }
    pub fn rows(&self, first: usize, width: usize, height: usize, out: &mut [u8]) {
        let count = out.len() / (width * 3);
        if out.len() < 512 * 1024 {
            self.stripe(first, width, height, out);
            return;
        }
        let stride = count.div_ceil(4);
        std::thread::scope(|scope| {
            for (i, chunk) in out.chunks_mut(stride * width * 3).enumerate() {
                scope.spawn(move || self.stripe(first + i * stride, width, height, chunk));
            }
        })
    }
    pub(crate) fn stripe(&self, first: usize, width: usize, height: usize, out: &mut [u8]) {
        let s = self.s;
        if width == self.width && height == self.height && self.step == 1 {
            if let Some(table) = self.xt.as_ref() {
                return if matches!(s.flip, 5..=8) {
                    self.xrows::<true>(first, out, table)
                } else {
                    self.xrows::<false>(first, out, table)
                };
            }
        }
        if self.step == 1
            && self.four.is_none()
            && s.channels == 1
            && s.xtrans.is_none()
            && matches!(
                s.colors,
                [0, 1, 1, 2] | [1, 2, 0, 1] | [2, 1, 1, 0] | [1, 0, 2, 1]
            )
        {
            if width == self.width && height == self.height {
                return self.bayer_rows(first, out);
            }
            // A small JPEG reduction used to repeat the entire green stencil
            // for every neighbour at every output pixel. Reuse the same
            // seven-row cache as full size, keeping only one source strip.
            let n = out.len() / (3 * width);
            if height * 3 >= self.height * 2 && n <= 32 && n != 0 {
                let top = first * self.height / height;
                let end = (first + n - 1) * self.height / height + 1;
                let mut strip = vec![0; (end - top) * self.width * 3];
                self.bayer_rows(top, &mut strip);
                for (j, row) in out.chunks_exact_mut(3 * width).enumerate() {
                    let start = ((first + j) * self.height / height - top) * self.width;
                    for (i, pixel) in row.chunks_exact_mut(3).enumerate() {
                        let off = (start + i * self.width / width) * 3;
                        pixel.copy_from_slice(&strip[off..off + 3]);
                    }
                }
                return;
            }
        }
        for (j, row) in out.chunks_exact_mut(width * 3).enumerate() {
            let v = (first + j) * self.height / height;
            for (i, pixel) in row.chunks_exact_mut(3).enumerate() {
                let u = if width == self.width {
                    i
                } else {
                    i * self.width / width
                };
                let (x, y) = match s.flip {
                    2 => (self.width - 1 - u, v),
                    3 => (self.width - 1 - u, self.height - 1 - v),
                    4 => (u, self.height - 1 - v),
                    5 => (v, u),
                    6 => (v, self.width - 1 - u),
                    7 => (self.height - 1 - v, self.width - 1 - u),
                    8 => (self.height - 1 - v, u),
                    _ => (u, v),
                };
                let (x, y) = (s.area[0] + x * self.step, s.area[1] + y * self.step);
                let raw = self.raw(x, y);
                pixel.copy_from_slice(&self.rgb(raw, x, y));
            }
        }
    }
}
#[inline(always)]
fn dot(a: [f32; 3], b: [f32; 3]) -> f32 {
    a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
}

// Residual red/blue cast after the camera's global white balance.
// Anchor each grid point in sensor coordinates, before orientation.
struct MixedLight {
    cast: [[f32; 8]; 8],
    scale: [f32; 2],
}
impl MixedLight {
    fn estimate(s: &Sensor, gains: [f32; 3], white: f32) -> Option<Box<Self>> {
        let [x, y, w, h] = s.area;
        if w < 128 || h < 128 {
            return None;
        }
        // Under cool light a narrow neutral range can hide the variance
        // of coloured surfaces, creating false evidence for a second lamp.
        let (neutral_limit, opposite_weight) = if gains[2] < gains[0] {
            (0.34, 0.7)
        } else {
            (0.24, 0.25)
        };
        let mut bins = [[(0f32, 0f32, 0usize); 8]; 8];
        let mut total = 0;
        let mut dark = 0;
        let step = 6 * (s.sample_pitch() / 2).max(1);
        for j in (y..y + h - 5).step_by(step) {
            for i in (x..x + w - 5).step_by(step) {
                // A complete 6x6 period covers both X-Trans and Bayer.
                let mut sum = [0u32; 3];
                for v in j..j + 6 {
                    for u in i..i + 6 {
                        let k = match &s.xtrans {
                            Some(map) => map[v % 6 * 6 + u % 6],
                            None => s.colors[v % 2 * 2 + u % 2],
                        };
                        sum[k] += s.pixels[v * s.w + u] as u32;
                    }
                }
                let count = if s.xtrans.is_some() {
                    [8., 20., 8.]
                } else {
                    [9., 18., 9.]
                };
                let mean = |k: usize| (sum[k] as f32 / count[k] - s.black) * gains[k];
                let g = mean(1);
                total += 1;
                if g < white * 0.04 {
                    dark += 1
                }
                if g < white * 0.0009 || g < 5. || g > white * 0.24 {
                    continue;
                }
                let (r, b) = (mean(0) / g, mean(2) / g);
                let d = (r - b) * 0.5;
                // Exclude saturated colours and green/magenta outliers.
                if d.abs() > neutral_limit || (r + b - 2.).abs() > 0.11 {
                    continue;
                }
                let cell = &mut bins[(j - y) * 8 / h][(i - x) * 8 / w];
                cell.0 += d;
                cell.1 += d * d;
                cell.2 += 1;
            }
        }
        if dark * 4 < total * 3 {
            return None;
        }
        let mut trusted = [[(0., 0.); 8]; 8];
        let (mut cool, mut warm) = (0, 0);
        for (row, out) in bins.iter().zip(&mut trusted) {
            for (&(sum, sq, n), value) in row.iter().zip(out) {
                if n < 8 || n * 512 < total {
                    continue;
                }
                let avg = sum / n as f32;
                if sq / n as f32 - avg * avg > 0.012 {
                    continue;
                }
                warm += usize::from(avg > 0.08);
                cool += usize::from(avg < -0.08);
                *value = (sum, n as f32);
            }
        }
        if warm < 3 || cool < 3 {
            return None;
        }
        // Neutrals give evidence for the light on nearby coloured
        // surfaces. Interpolate ratios by sample count, not by pixel hue.
        let mut cast = [[0.; 8]; 8];
        for (j, row) in cast.iter_mut().enumerate() {
            for (i, value) in row.iter_mut().enumerate() {
                let (mut sum, mut weight) = (0., 0.);
                for (v, line) in trusted.iter().enumerate() {
                    for (u, &(d, n)) in line.iter().enumerate() {
                        let r2 = i.abs_diff(u).pow(2) + j.abs_diff(v).pow(2);
                        if r2 <= 5 {
                            // Keep opposite casts across a lighting boundary from
                            // cancelling a well supported local estimate.
                            let (center, count) = trusted[j][i];
                            let opposed = count > 0. && center * d < -0.004 * count * n;
                            let k = if opposed { opposite_weight } else { 1. } / (1. + r2 as f32);
                            sum += k * d;
                            weight += k * n;
                        }
                    }
                }
                // Cool illumination can produce strong opposing sky and
                // ground colours even under a single source.
                let strength = (gains[2] / gains[0]).min(1.).powi(2);
                *value = strength * (sum / weight.max(12.)).clamp(-0.185, 0.185);
            }
        }
        Some(Box::new(Self {
            cast,
            scale: [8. / w as f32, 8. / h as f32],
        }))
    }
    #[inline(always)]
    fn at(&self, x: usize, y: usize) -> f32 {
        let axis = |i: usize, k: usize| {
            let u = (i as f32 * self.scale[k] - 0.5).clamp(0., 7.);
            let a = (u as usize).min(6);
            (a, u - a as f32)
        };
        let (u, fx) = axis(x, 0);
        let (v, fy) = axis(y, 1);
        let along = |r: usize| self.cast[r][u] * (1. - fx) + self.cast[r][u + 1] * fx;
        along(v) * (1. - fy) + along(v + 1) * fy
    }
}

// Four-filter Canon sensors cannot be processed as RGB Bayer. Average
// co-located colour planes, then transform the four responses into RGB.
struct Four {
    cfa: [u8; 16],
    transform: [[f32; 4]; 3],
}
impl Four {
    fn new(s: &Sensor) -> Option<Self> {
        if s.channels != 1 {
            return None;
        }
        let (cfa, mut transform) = match s.name.as_str() {
            "DSC-F828" => (
                *b"3021302130213021",
                [
                    [1.63739, -0.25276, -0.00354, -0.38109],
                    [0.06719, 0.82237, -0.53058, 0.64103],
                    [-0.00090, -0.35515, 1.41533, -0.05928],
                ],
            ),
            "Canon PowerShot G1" => (
                *b"0132013201320132",
                [
                    [-1.67179, 2.29819, -2.67704, 3.05064],
                    [0.59133, -0.44168, 0.10730, 0.74304],
                    [0.17381, 0.84430, 1.17076, -1.18886],
                ],
            ),
            "Canon PowerShot Pro70" => (
                *b"3210230132012310",
                [
                    [-0.62577, 3.13727, -4.23645, 2.72495],
                    [0.74501, -0.474, 0.08616, 0.64283],
                    [-0.34937, 0.77248, 1.50136, -0.92447],
                ],
            ),
            _ => return None,
        };
        let mut sum = [0f64; 4];
        for y in (0..s.h).step_by(7) {
            for x in (0..s.w).step_by(7) {
                let c = (cfa[y % 8 * 2 + x % 2] - 48) as usize;
                sum[c] += (s.pixels[y * s.w + x] as f32 - s.black).max(0.) as f64;
            }
        }
        for row in &mut transform {
            for i in 0..4 {
                row[i] *= (sum[1] / sum[i].max(1.)).clamp(0.3, 3.) as f32
            }
        }
        Some(Self { cfa, transform })
    }
    fn pixel(&self, s: &Sensor, x: usize, y: usize) -> [f32; 3] {
        let mut sum = [0f32; 4];
        let mut count = [0f32; 4];
        for j in y.saturating_sub(1)..=(y + 1).min(s.h - 1) {
            for i in x.saturating_sub(1)..=(x + 1).min(s.w - 1) {
                let c = (self.cfa[j % 8 * 2 + i % 2] - 48) as usize;
                sum[c] += s.pixels[j * s.w + i] as f32 - s.black;
                count[c] += 1.;
            }
        }
        for k in 0..4 {
            sum[k] /= count[k].max(1.)
        }
        self.transform
            .map(|v| s.black + (0..4).map(|k| v[k] * sum[k]).sum::<f32>())
    }
}

// The half-size filter integrates all colours. Single-site sampling
// interpolates only the two colours missing from the sensor location.
struct SamplePhase {
    cell: [usize; 4],
    sites: [Vec<(u32, u32)>; 3],
    scale: [f32; 3],
}
impl SamplePhase {
    fn plan(c: [usize; 36], width: usize, half: bool) -> Box<[Self; 36]> {
        Box::new(std::array::from_fn(|i| {
            let mut sites: [Vec<_>; 3] = Default::default();
            let taps: &[u32] = if half {
                &[2, 8, 15, 15, 8, 2]
            } else {
                &[1, 2, 3, 2, 1]
            };
            let mut totals = [0u32; 3];
            for y in 0..taps.len() {
                for x in 0..taps.len() {
                    let k = c[(i / 6 + y + 4) % 6 * 6 + (i % 6 + x + 4) % 6];
                    let weight = taps[x] * taps[y];
                    if !half && k == c[i] {
                        continue;
                    }
                    sites[k].push(((y * width + x) as u32, weight));
                    totals[k] += weight;
                }
            }
            Self {
                cell: std::array::from_fn(|j| c[(i / 6 + j / 2) % 6 * 6 + (i % 6 + j % 2) % 6]),
                sites,
                scale: totals.map(|n| {
                    if half {
                        1. / n.max(1) as f32
                    } else {
                        n.max(1) as f32
                    }
                }),
            }
        }))
    }
}
// The 6x6 X-Trans pattern repeats. Cache the nearest red and blue
// positions and the axes of the green interpolation stencil.
#[derive(Clone, Copy)]
struct Chroma {
    indices: [u32; 8],
    weights: &'static [[f32; 8]; 2],
}
#[derive(Clone, Copy)]
struct XPhase {
    color: usize,
    axis: isize,
    cross: isize,
    red: Chroma,
    blue: Chroma,
}
impl XPhase {
    fn plan(s: &Sensor) -> Option<Box<[Self; 36]>> {
        let c = s.xtrans?;
        if c.iter().any(|&k| k > 2) {
            return None;
        }
        let pitch = s.area[2] + 6;
        if pitch > u32::MAX as usize / 7 {
            return None;
        }
        let mut valid = true;
        let table = std::array::from_fn(|i| {
            let at = |x: usize, y: usize| c[(i / 6 + y + 5) % 6 * 6 + (i % 6 + x + 5) % 6];
            // The 7x7 window has three layouts around a missing colour.
            // Select at most eight taps in a consistent axial orientation.
            // Use a unit-DC low-pass filter normally. For persistent
            // chroma texture the second unit-DC stencil fits isotropic waves
            // at 0.11..0.25 cycles/pixel with ridge penalty 0.015.
            // Blend 35% of this fit into the ordinary stencil offline
            // to retain luminance contrast on fine opponent-colour lines.
            let mut positions = |k| {
                if c[i] == k {
                    return Chroma {
                        indices: [(pitch * 3 + 3) as u32; 8],
                        weights: &[[1., 0., 0., 0., 0., 0., 0., 0.]; 2],
                    };
                }
                let mut sites = Vec::with_capacity(12);
                for y in 0..7 {
                    for x in 0..7 {
                        if at(x + 4, y + 4) == k {
                            let dx = x as isize - 3;
                            let dy = y as isize - 3;
                            sites.push((dx * dx + dy * dy, dx, dy, y * pitch + x));
                        }
                    }
                }
                sites.sort_unstable();
                if sites.len() == 10 && sites[3].1 * sites[0].1 + sites[3].2 * sites[0].2 < 0 {
                    sites.swap(3, 4);
                }
                if sites.len() == 11 {
                    let near = sites[0];
                    sites[5..9].sort_by_key(|p| (p.1 * near.1 + p.2 * near.2).abs());
                }
                let (order, weights) = match sites.len() {
                    10 => (
                        [0, 1, 2, 4, 6, 7, 8, 9],
                        &[
                            [
                                0.5628, 0.43353, 0.17185, 0.15847, -0.09248, -0.09248, -0.07085,
                                -0.07085,
                            ],
                            [
                                0.61132, 0.45008, 0.18398, 0.15650, -0.11542, -0.11542, -0.08552,
                                -0.08552,
                            ],
                        ],
                    ),
                    11 => (
                        [0, 1, 2, 7, 8, 9, 10, 0],
                        &[
                            [
                                0.56455, 0.34724, 0.34724, -0.07864, -0.07864, -0.05088, -0.05088,
                                0.0,
                            ],
                            [
                                0.61208, 0.36625, 0.36625, -0.10442, -0.10442, -0.06787, -0.06787,
                                0.00000,
                            ],
                        ],
                    ),
                    12 => (
                        [0, 1, 2, 3, 4, 5, 6, 7],
                        &[
                            [
                                0.51218, 0.51218, 0.09229, 0.09229, -0.05224, -0.05224, -0.05224,
                                -0.05224,
                            ],
                            [
                                0.54905, 0.54903, 0.08906, 0.08906, -0.06905, -0.06905, -0.06905,
                                -0.06905,
                            ],
                        ],
                    ),
                    _ => {
                        valid = false;
                        ([0; 8], &[[0.; 8]; 2])
                    }
                };
                Chroma {
                    indices: order.map(|i| sites.get(i).map_or(0, |s| s.3 as u32)),
                    weights,
                }
            };
            let w = s.w as isize;
            let (axis, cross) = if at(0, 1) == 1 && at(2, 1) == 1 {
                (1, if at(1, 0) == 1 { w } else { -w })
            } else {
                (w, if at(0, 1) == 1 { 1 } else { -1 })
            };
            XPhase {
                color: c[i],
                axis,
                cross,
                red: positions(0),
                blue: positions(2),
            }
        });
        valid.then(|| Box::new(table))
    }
}
impl View<'_> {
    // Roberts gradients in the white-balanced mosaic. A locally coherent
    // edge has nearly rank-one gradient covariance. Genuine chromatic
    // modulation adds variation across the CFA directions.
    fn coherent(&self, x: usize, y: usize, table: &[XPhase; 36]) -> (f32, f32) {
        let s = self.s;
        if x + 10 >= s.w || y + 10 >= s.h {
            return (0., 1.);
        }
        let (mut xx, mut xy, mut yy) = (0f32, 0f32, 0f32);
        // Over one complete CFA period, count only the residuals that
        // change sign. A uniform colour cast must not trigger fine detail.
        let mut sum = [0f32; 3];
        let mut energy = 0f32;
        // Grid samples lie on multiples of 12, also complete CFA periods.
        for j in 2..8 {
            let v = y + j;
            for col in 2..8 {
                let u = x + col;
                let ph = &table[j % 6 * 6 + col % 6];
                if ph.color == 1 {
                    continue;
                }
                let i = (v * s.w + u) as isize;
                let g = (s.pixels[(i + ph.axis) as usize] as f32
                    + s.pixels[(i - ph.axis) as usize] as f32)
                    * 0.5;
                let d =
                    (s.pixels[i as usize] as f32 - s.black) * self.gains[ph.color] + (s.black - g);
                let d = d.clamp(-4. * self.fine_limit, 4. * self.fine_limit);
                sum[ph.color] += d;
                energy += d.abs();
            }
        }
        let energy = (energy - sum[0].abs() - sum[2].abs()) / 16.;
        for j in (0..10).step_by(2) {
            for col in (0..10).step_by(2) {
                let i = j % 6 * 6 + col % 6;
                let src = (y + j) * s.w + x + col;
                let sample = |delta: usize, pos: usize| {
                    let k = table[i + delta].color;
                    (s.pixels[src + pos] as f32 - s.black) * self.gains[k]
                };
                let a = sample(0, 0) - sample(7, s.w + 1);
                let b = sample(1, 1) - sample(6, s.w);
                xx += a * a;
                xy += a * b;
                yy += b * b;
            }
        }
        let trace = xx + yy + self.fine_limit * self.fine_limit * 0.8;
        let degree = ((xx - yy) * (xx - yy) + 4. * xy * xy) / (trace * trace + 1.);
        (
            ((degree - 0.76) * 11.).clamp(0., 1.),
            1. - ((energy / self.fine_limit - 1.4) / 0.6).clamp(0., 1.),
        )
    }
    // Interpolate four sites at stride three. Keep the scalar summation
    // order, including both lift terms, to preserve the final curve indices.
    #[cfg(target_arch = "aarch64")]
    #[inline(always)]
    fn x_four(
        &self,
        i: isize,
        ph: &XPhase,
        gains: [f32; 4],
        tx: [f32; 4],
        line: [[f32; 2]; 2],
    ) -> [f32; 4] {
        let s = self.s;
        // SAFETY: vld3_u16 reads a checked slice of twelve u16, all other
        // loads and stores use four-element arrays of the matching type.
        unsafe {
            use std::arch::aarch64::*;
            let p = |d: isize| {
                let j = (i + d) as usize;
                vcvtq_f32_u32(vmovl_u16(vld3_u16(s.pixels[j..j + 12].as_ptr()).0))
            };
            let add = vaddq_f32;
            let sub = vsubq_f32;
            let mul = vmulq_n_f32;
            let (a, b) = (p(-ph.axis), p(ph.axis));
            let (c, d) = (p(-ph.cross), p(2 * ph.cross));
            let pair = |u: isize, v: isize| {
                add(p(v * ph.cross - u * ph.axis), p(v * ph.cross + u * ph.axis))
            };
            let axial = add(a, b);
            let outer = pair(2, 0);
            let across = sub(pair(2, -2), pair(1, -2));
            let near = pair(1, 1);
            let far = pair(2, 1);
            let base = sub(mul(axial, 50.), mul(outer, 16.));
            let base = add(add(base, mul(c, 36.)), mul(d, 8.));
            let base = sub(
                add(add(base, mul(across, 8.)), mul(near, 11.)),
                mul(far, 3.),
            );
            let correction = sub(
                sub(
                    sub(mul(add(outer, near), 8.), mul(axial, 12.)),
                    mul(far, 4.),
                ),
                mul(across, 2.),
            );
            let lift = sub(
                sub(sub(mul(p(0), 5.), p(-2 * ph.cross)), pair(2, -1)),
                pair(1, 2),
            );

            let [weight, amount] = [0, 1].map(|c| {
                let f = line[0][c];
                add(vdupq_n_f32(f), mul(vld1q_f32(tx.as_ptr()), line[1][c] - f))
            });
            let gain = vld1q_f32(gains.as_ptr());
            let lift = vmulq_f32(lift, gain);
            let g = mul(
                add(
                    add(base, mul(lift, 2.6)),
                    vmulq_f32(amount, add(correction, mul(lift, 6.15))),
                ),
                1. / 128.,
            );
            let margin = mul(add(vabdq_f32(a, b), vabdq_f32(c, d)), 0.26);
            let min = vminq_f32;
            let max = vmaxq_f32;
            let green = min(
                max(g, sub(min(min(a, b), min(c, d)), margin)),
                add(max(max(a, b), max(c, d)), margin),
            );
            let residual = sub(vmulq_f32(p(0), gain), green);
            let chroma = sub(residual, mul(sub(gain, vdupq_n_f32(1.)), s.black));
            let v = sub(residual, vmulq_f32(weight, chroma));
            let mut val = [0f32; 4];
            vst1q_f32(val.as_mut_ptr(), v);
            val
        }
    }
    fn xrows<const TRANSPOSE: bool>(&self, first: usize, out: &mut [u8], table: &[XPhase; 36]) {
        let s = self.s;
        let n = out.len() / (3 * self.width);
        let transpose = TRANSPOSE;
        let reverse = matches!(s.flip, 2 | 3 | 6 | 7);
        let bottom = matches!(s.flip, 3 | 4 | 7 | 8);
        let v = if bottom {
            self.height - first - n
        } else {
            first
        };
        let (left, start, w, count) = if transpose {
            (s.area[0] + v, s.area[1], n, self.width)
        } else {
            (s.area[0], s.area[1] + v, self.width, n)
        };
        assert!(s.w.checked_mul(s.h).is_some_and(|n| n <= s.pixels.len()));
        // Portrait stripes span only a few sensor columns. Rebase the
        // cached positions once rather than allocating full sensor rows.
        let pitch = w + 6;
        let cropped;
        let table = if transpose {
            let full = s.area[2] + 6;
            cropped = table.map(|mut ph| {
                for taps in [&mut ph.red, &mut ph.blue] {
                    taps.indices = taps
                        .indices
                        .map(|i| (i as usize / full * pitch + i as usize % full) as u32);
                }
                ph
            });
            &cropped
        } else {
            table
        };
        // A tap must start in the seven-pixel horizontal halo. Validate once
        // per stripe, including rebased portrait tables, in release builds.
        for ph in table {
            let (axis, cross) = (ph.axis, ph.cross.unsigned_abs());
            assert!((axis == 1 && cross == s.w) || (axis == s.w as isize && cross == 1));
            for taps in [&ph.red, &ph.blue] {
                assert!(taps
                    .indices
                    .iter()
                    .all(|&i| (i as usize) < 7 * pitch && i as usize % pitch <= 6));
            }
        }
        // Rebase six sets of taps per output row, keeping just seven
        // physical rows of residuals even at a ring wrap.
        let mut delta = vec![0f32; 7 * pitch];

        // A rotated strip spans thousands of sensor rows. The X-Trans
        // phase and the seven-row ring coincide after 42 rows.
        let ring = delta.len();
        let rebase = |row: usize| -> [XPhase; 6] {
            let pos = row % 7 * pitch;
            let y = start + row;
            std::array::from_fn(|k| {
                let mut ph = table[y % 6 * 6 + k];
                for taps in [&mut ph.red, &mut ph.blue] {
                    taps.indices = taps.indices.map(|i| {
                        let t = pos + i as usize;
                        if t < ring {
                            t as u32
                        } else {
                            (t - ring) as u32
                        }
                    });
                }
                ph
            })
        };
        let phases = (TRANSPOSE && count > 84).then(|| (0..42).map(rebase).collect::<Vec<_>>());

        // Include the three-pixel halo and one cell for interpolation.
        let first_cell = left.saturating_sub(8) / 12;
        let last_cell = (left + w).saturating_sub(3) / 12 + 1;
        let mut confidence = vec![[[0., 1.]; 2]; last_cell + 1 - first_cell];
        let mut line = vec![[0., 1.]; confidence.len()];
        let mut previous = usize::MAX;
        let mut fine = vec![false; confidence.len() - 1];
        let low = left.saturating_sub(3).max(2);
        let high = (left + w + 3).min(s.w.saturating_sub(2));
        // A twelve-pixel cell starts at x ≡ 5 (mod 12). Sites three apart
        // share the stencil orientation, but alternate red and blue gains.
        // Verify that symmetry first and leave partial cells to the scalar loop.
        #[cfg(target_arch = "aarch64")]
        let (head, tail) = {
            let grouped = table.chunks_exact(6).all(|row| {
                (0..3).all(|k| {
                    let (a, b) = (&row[k], &row[k + 3]);
                    (a.color == 1 && b.color == 1)
                        || (a.color != 1 && b.color != 1 && a.axis == b.axis && a.cross == b.cross)
                })
            });
            let a = low.saturating_sub(5).div_ceil(12) * 12 + 5;
            // The third group starts two columns later, and its rightmost
            // stencil tap is two further columns beyond that.
            let b = high.min(s.w.saturating_sub(4)).saturating_sub(5) / 12 * 12 + 5;
            if grouped && a < b {
                (a, b)
            } else {
                (low, low)
            }
        };
        #[cfg(not(target_arch = "aarch64"))]
        let (head, tail) = (low, low);
        for j in 0..count + 6 {
            let y = (start + j).saturating_sub(2);
            let slot = j % 7 * pitch;
            if y >= 3 && y + 1 < s.h {
                let phase = &table[(y - 1) % 6 * 6..];
                let gy = (y - 1).saturating_sub(5);
                if gy / 12 != previous {
                    let adjacent = previous.wrapping_add(1) == gy / 12 && previous != usize::MAX;
                    previous = gy / 12;
                    for (u, value) in confidence.iter_mut().enumerate() {
                        let col = (first_cell + u) * 12;
                        let sample = |row| {
                            let (a, b) = self.coherent(col, row, table);
                            [a, b]
                        };
                        value[0] = if adjacent {
                            value[1]
                        } else {
                            sample(previous * 12)
                        };
                        value[1] = sample((previous + 1) * 12);
                    }
                    // Keep high-energy cells, and also accept sustained chroma
                    // if the signal is strong enough at every corner.
                    for (m, p) in fine.iter_mut().zip(confidence.windows(2)) {
                        let [a, b, c, d] = [p[0][0][1], p[1][0][1], p[0][1][1], p[1][1][1]];
                        *m = a + b + c + d < 1. || a.max(b).max(c).max(d) < 0.6;
                    }
                }
                // All colour sites on this row share the vertical blend.
                // Preserve the order of the two linear interpolations.
                let mix = |a: f32, b: f32, t: f32| a + (b - a) * t;
                let ty = (gy % 12) as f32 / 12.;
                for (cur, [a, b]) in line.iter_mut().zip(&confidence) {
                    *cur = [0, 1].map(|c| mix(a[c], b[c], ty));
                }
                #[cfg(target_arch = "aarch64")]
                if head < tail {
                    for k in 0..3 {
                        let ph = &phase[(5 + k) % 6];
                        if ph.color == 1 {
                            continue;
                        }
                        let pair = [self.gains[ph.color], self.gains[phase[(8 + k) % 6].color]];
                        let tx = [0, 3, 6, 9].map(|i| (k + i) as f32 / 12.);
                        let gains = [0, 1, 0, 1].map(|i| pair[i]);
                        for col in (head..tail).step_by(12) {
                            let x = col + k;
                            let i = ((y - 1) * s.w + x) as isize;
                            let index = (col - 5) / 12 - first_cell;
                            let v = self.x_four(i, ph, gains, tx, [line[index], line[index + 1]]);
                            for (u, d) in v.into_iter().enumerate() {
                                delta[slot + x + 3 - left + 3 * u] = d;
                            }
                        }
                    }
                }
                for x in (low..head).chain(tail..high) {
                    let ph = &phase[x % 6];
                    if ph.color == 1 {
                        continue;
                    }
                    let i = ((y - 1) * s.w + x) as isize;
                    // SAFETY: the validated axes span one row and one column.
                    // All offsets below move at most two in either direction.
                    // x and y-1 are both inside the two-pixel sensor border,
                    // and s.pixels covers the complete checked rectangle.
                    let p = |d: isize| unsafe { *s.pixels.get_unchecked((i + d) as usize) as f32 };
                    let (a, b) = (p(-ph.axis), p(ph.axis));
                    let (c, d) = (p(-ph.cross), p(2 * ph.cross));
                    // Symmetric 5x5 luma interpolation on the X-Trans lattice.
                    // The green weights sum to 128. The five same-colour
                    // neighbours supply a zero-DC high-frequency correction.
                    let pair = |u: isize, v: isize| {
                        p(v * ph.cross - u * ph.axis) + p(v * ph.cross + u * ph.axis)
                    };
                    let axial = a + b;
                    let outer = pair(2, 0);
                    let across = pair(2, -2) - pair(1, -2);
                    let near = pair(1, 1);
                    let far = pair(2, 1);
                    let base =
                        50. * axial - 16. * outer + 36. * c + 8. * d + 8. * across + 11. * near
                            - 3. * far;
                    // Where the colour difference is nearly constant, use a
                    // wider green stencil and more same-channel detail. The
                    // adjustment has zero DC response for a uniform patch.
                    let correction = 8. * (outer + near) - 12. * axial - 4. * far - 2. * across;
                    let lift = 5. * p(0) - p(-2 * ph.cross) - pair(2, -1) - pair(1, 2);
                    let gx = x.saturating_sub(5);
                    let tx = (gx % 12) as f32 / 12.;
                    let k = gx / 12 - first_cell;
                    let [weight, amount] = [0, 1].map(|c| mix(line[k][c], line[k + 1][c], tx));
                    let lift = lift * self.gains[ph.color];
                    let g = (base + 2.6 * lift + amount * (correction + 6.15 * lift)) / 128.;
                    let margin = 0.26 * ((a - b).abs() + (c - d).abs());
                    let green = g.clamp(
                        a.min(b).min(c).min(d) - margin,
                        a.max(b).max(c).max(d) + margin,
                    );
                    let gain = self.gains[ph.color];
                    let residual = p(0) * gain - green;
                    let chroma = residual - s.black * (gain - 1.);

                    let v = residual - weight * chroma;
                    let idx = slot + x + 3 - left;
                    delta[idx] = v;
                }
            }
            if j < 6 {
                continue;
            }
            let y = y - 4;
            let pos = (j - 6) % 7 * pitch;
            let green = (pos + 3 * pitch) % delta.len() + 3;
            let tmp;
            let phase = if let Some(rows) = &phases {
                &rows[(j - 6) % 42]
            } else {
                tmp = rebase(j - 6);
                &tmp
            };
            // The chroma choice is constant on a twelve-pixel cell.
            // Split only at sensor-aligned boundaries, even on a rotated strip.
            let mut begin = 0;
            while begin < w {
                let cell = (left + begin).saturating_sub(5) / 12;
                let detail = fine[cell - first_cell] as usize;
                let end = (12 * cell + 17 - left).min(w);
                for i in begin..end {
                    let x = i + left;
                    let raw = if x >= 5 && y >= 5 && x + 5 < s.w && y + 5 < s.h {
                        let ph = &phase[x % 6];
                        let center = s.pixels[y * s.w + x] as f32;
                        let data = &delta[i..];
                        let g = if ph.color == 1 {
                            center
                        } else {
                            center * self.gains[ph.color] - data[green]
                        };
                        let recover = |k: usize, taps: &Chroma| {
                            if ph.color == k {
                                return center;
                            }
                            // SAFETY: pos and delta.len() are multiples of pitch.
                            // Rebasing preserves each checked column (0..=6)
                            // and wraps rows into 0..7. The slice starts at
                            // i < w, hence i + 6 < pitch = w + 6.
                            let t = taps
                                .indices
                                .map(|off| unsafe { *data.get_unchecked(off as usize) });
                            let weights = &taps.weights[detail];
                            let mean = (0..8).map(|i| t[i] * weights[i]).sum::<f32>();
                            let error = (t[0] - t[1]).abs();
                            let diff = mean - self.s.black * (self.gains[k] - 1.);
                            // Suppress weak, inconsistent opponent colour. Bound the
                            // correction to preserve saturated textile transitions.
                            let bound = (0.21 * error).min(0.13 * self.fine_limit);
                            let shrink = diff.clamp(-bound, bound);
                            (g + mean - shrink) / self.gains[k]
                        };
                        [recover(0, &ph.red), g, recover(2, &ph.blue)]
                    } else {
                        self.raw(x, y)
                    };
                    let (a, b) = if transpose { (j - 6, i) } else { (i, j - 6) };
                    let col = if reverse { self.width - 1 - a } else { a };
                    let row = if bottom { n - 1 - b } else { b };
                    let offset = (row * self.width + col) * 3;
                    out[offset..offset + 3].copy_from_slice(&self.rgb(raw, x, y));
                }
                begin = end;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn linear_dng_never_uses_a_four_filter_mosaic() {
        let mut s =
            crate::decode::decode(crate::PORTRAIT_DNG, 96, 96 * 64).unwrap();
        s.name = "DSC-F828".into();
        s.channels = 3;
        s.pixels.clear();
        assert!(Four::new(&s).is_none());
    }

    #[test]
    fn noise_floor_preserves_small_lights_and_partial_edges() {
        let mut s =
            crate::decode::decode(crate::PORTRAIT_DNG, 96, 96 * 64).unwrap();
        s.black = 1024.;
        s.area = [1, 2, 49, 49];
        s.pixels.fill(1024);
        for p in s.pixels.iter_mut().step_by(3) {
            *p = 1027;
        }
        assert!(at_noise_floor(&s, 15360.));
        let corner = 50 * s.w + 49;
        s.pixels[corner] = 1040;
        assert!(!at_noise_floor(&s, 15360.));
        s.pixels[corner] = 1024;
        s.pixels[5 * s.w + 6] = 2048;
        assert!(!at_noise_floor(&s, 15360.));
    }

    #[test]
    fn mixed_light_keeps_extreme_camera_neutrals() {
        let mut s =
            crate::decode::decode(crate::PORTRAIT_DNG, 96, 96 * 64).unwrap();
        for wb in [[1., 4.1, 9.], [365., 302., 1550.]] {
            s.wb = wb;
            let v = View::new(&s);
            assert_eq!(v.gains, wb.map(|g| g / wb[1]));
        }
        for wb in [[0., 1., 1.], [f32::NAN, 1., 1.], [1., 1., 32.]] {
            s.wb = wb;
            let v = View::new(&s);
            assert!(v.gains.iter().all(|g| g.is_finite() && *g > 0. && *g < 6.));
        }
    }

    #[test]
    fn bayer_groups_match_scalar_at_each_phase() {
        let mut s =
            crate::decode::decode(crate::PORTRAIT_DNG, 96, 96 * 64).unwrap();
        s.wb = [1.75, 1., 2.125];
        s.black = 62.5;
        s.flip = 1;
        s.area = [3, 1, 89, 61];
        let mut state = 172u32;
        for v in &mut s.pixels {
            state = state.wrapping_mul(1664525).wrapping_add(1013904223);
            *v = (state >> 18) as u16;
        }
        for phase in [[0, 1, 1, 2], [1, 2, 0, 1], [1, 0, 2, 1], [2, 1, 1, 0]] {
            s.colors = phase;
            let mut view = View::new(&s);
            for local in [false, true] {
                if local {
                    view.local = Some(Box::new(super::MixedLight {
                        cast: std::array::from_fn(|j| {
                            std::array::from_fn(|i| (i as f32 - j as f32) * 0.025)
                        }),
                        scale: [8. / 89., 8. / 61.],
                    }));
                }
                let mut rgb = vec![0; 3 * 89 * 61];
                view.rows(0, 89, 61, &mut rgb);
                for (i, p) in rgb.chunks_exact(3).enumerate() {
                    let (x, y) = (i % 89 + 3, i / 89 + 1);
                    assert_eq!(p, view.rgb(view.raw(x, y), x, y));
                }
            }
        }
    }

    #[test]
    fn strip_cache_is_independent_of_orientation_and_crop() {
        let xt = [
            1, 1, 0, 1, 1, 2, 1, 1, 2, 1, 1, 0, 2, 0, 1, 0, 2, 1, 1, 1, 2, 1, 1, 0, 1, 1, 0, 1, 1,
            2, 0, 2, 1, 2, 0, 1,
        ];
        for xtrans in [None, Some(xt)] {
            for [x, y, w, h] in [[0, 0, 96, 64], [1, 3, 90, 55]] {
                let mut s =
                    crate::decode::decode(crate::PORTRAIT_DNG, 96, 96 * 64)
                        .unwrap();
                s.area = [x, y, w, h];
                s.flip = 1;
                s.xtrans = xtrans;
                s.wb = [1.7, 1., 1.4];
                let mut base = vec![0; w * h * 3];
                let normal = View::new(&s);
                normal.rows(0, w, h, &mut base);
                if xtrans.is_none() {
                    for (i, p) in base.chunks_exact(3).enumerate() {
                        assert_eq!(
                            p,
                            normal.rgb(normal.raw(x + i % w, y + i / w), x + i % w, y + i / w)
                        );
                    }
                } else {
                    assert!(normal.xt.is_some());
                }
                for flip in 1..=8 {
                    s.flip = flip;
                    let v = View::new(&s);
                    let mut test = vec![0; w * h * 3];
                    for (i, batch) in test.chunks_mut(17 * v.width * 3).enumerate() {
                        v.rows(i * 17, v.width, v.height, batch)
                    }
                    if xtrans.is_none() {
                        let (sw, sh) = (v.width * 3 / 4, v.height * 3 / 4);
                        let mut scaled = vec![0; sw * sh * 3];
                        for (i, batch) in scaled.chunks_mut(32 * sw * 3).enumerate() {
                            v.stripe(i * 32, sw, sh, batch);
                        }
                        for (i, rgb) in scaled.chunks_exact(3).enumerate() {
                            let row = (i / sw) * v.height / sh;
                            let col = (i % sw) * v.width / sw;
                            let j = (row * v.width + col) * 3;
                            assert_eq!(rgb, &test[j..j + 3]);
                        }
                    }
                    for r in 0..v.height {
                        for c in 0..v.width {
                            let (a, b) = match flip {
                                2 => (w - 1 - c, r),
                                3 => (w - 1 - c, h - 1 - r),
                                4 => (c, h - 1 - r),
                                5 => (r, c),
                                6 => (r, h - 1 - c),
                                7 => (w - 1 - r, h - 1 - c),
                                8 => (w - 1 - r, c),
                                _ => (c, r),
                            };
                            let i = (b * w + a) * 3;
                            let j = (r * v.width + c) * 3;
                            assert_eq!(
                                &base[i..i + 3],
                                &test[j..j + 3],
                                "rotation {flip} row {r} column {c}"
                            );
                        }
                    }
                }
            }
        }
    }
}
