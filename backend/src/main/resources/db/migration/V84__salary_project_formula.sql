-- 工资计算：按选题单独设置公式。
--
-- 需求：一次计算里不同选题可以用不同的工资公式——一键给全部选题套同一条公式、给某个选题单独改、
-- 勾选多个选题批量改成同一条。
--
-- salary_calculation.formula 仍是这次计算的「统一公式」：没有单独设置公式的选题都按它算。
-- salary_calculation_line.formula 是这一行所属选题单独设置的公式；NULL 表示沿用统一公式。
-- 同一次计算里同一个选题的各行要么都为 NULL，要么都是同一条公式（服务端按选题分组写入）。
-- 本迁移之前的行全部为 NULL，明细、计算过程、导出照旧按统一公式渲染，不需要回填。
ALTER TABLE salary_calculation_line ADD COLUMN formula VARCHAR(500) NULL;
