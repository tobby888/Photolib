#include <arm_neon.h>

static const uint8_t pl_zigzag[64] = {
  0,1,8,16,9,2,3,10,17,24,32,25,18,11,4,5,
  12,19,26,33,40,48,41,34,27,20,13,6,7,14,21,28,
  35,42,49,56,57,50,43,36,29,22,15,23,30,37,44,51,
  58,59,52,45,38,31,39,46,53,60,61,54,47,55,62,63
};

/* One bit per nonzero DCT coefficient in JPEG scan order. */
static inline uint64_t
nonzeros(const JCOEF *block)
{
  const uint8x16_t bits = {1,2,4,8,16,32,64,128,1,2,4,8,16,32,64,128};
  uint8x16x4_t zero;
  uint8x16_t mask[4];
  for (int i = 0; i < 4; i++) {
    uint16x8_t a = vceqzq_s16(vld1q_s16(block + 16*i));
    uint16x8_t b = vceqzq_s16(vld1q_s16(block + 16*i + 8));
    zero.val[i] = vmovn_high_u16(vmovn_u16(a), b);
  }
  for (int i = 0; i < 4; i++)
    mask[i] = vbicq_u8(bits, vqtbl4q_u8(zero, vld1q_u8(pl_zigzag + 16*i)));
  uint8x16_t pairs = vpaddq_u8(vpaddq_u8(mask[0], mask[1]), vpaddq_u8(mask[2], mask[3]));
  return vget_lane_u64(vreinterpret_u64_u8(vpadd_u8(vget_low_u8(pairs), vget_high_u8(pairs))), 0);
}
