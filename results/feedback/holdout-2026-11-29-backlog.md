# 需求池（由评测 trace 自动归并）

来源：/mnt/project-files/eval/holdout-2026-11-29/pr13/results.jsonl, /mnt/project-files/eval/holdout-2026-11-29/pr14/results.jsonl

- SQL 生成共 423 次，其中与本题前一次**完全相同**的重试 33 次
- 错答 58 条，归并到 14 个题族

| 题族 | 例题 | 错答 | 空结果 | 原样重试 / 总尝试 | 错误类 | SQL 线索 |
|---|---|---|---|---|---|---|
| J09 | 2026年4月华东中心仓有多少张出库单，一共出库多少件？ | 8 | 0 | 0/8 | — | COUNT_STAR_JOIN×7 |
| M08 | 和华南比呢？ | 8 | 0 | 0/7 | — | ADDR_REGION×6、COUNT_STAR_JOIN×6、DAILY_SUMMARY×1 |
| S04 | 上海的供应商里评分最高的1家是哪些？ | 7 | 5 | 17/43 | TABLE_SELECTION×23 | COUNT_STAR_JOIN×3 |
| S02 | 2026年4月观看人数最多的3场直播，主播和标题分别是什 | 6 | 1 | 1/25 | EXECUTION×6 | AUDIT_TIME×2 |
| J02 | 2026年4月销量最高的3个SKU，编码和规格是什么？ | 6 | 2 | 0/8 | — | DAILY_SUMMARY×4、AUDIT_TIME×2 |
| M11 | 按天看趋势呢？ | 5 | 0 | 0/10 | DIALECT×1 | DAILY_SUMMARY×5 |
| J14 | 2026年4月各快递公司的准时送达率是多少？ | 4 | 0 | 0/8 | — | COUNT_STAR_JOIN×4、AUDIT_TIME×4 |
| J23 | 2026年4月各退款原因（中文名称）的成功退款金额是多少 | 4 | 0 | 0/9 | — | AUDIT_TIME×4 |
| M15 | 按退款原因拆分呢？ | 3 | 0 | 6/17 | COLUMN×3 | AUDIT_TIME×3 |
| J16 | 2025年数码家电类目每个月的销售额是多少？ | 2 | 0 | 0/8 | — | — |
| M16 | 下钻到店铺看看 | 2 | 0 | 0/8 | — | — |
| J04 | 2026年4月缺货次数最多的2个仓库是哪些？ | 1 | 0 | 1/16 | — | COUNT_STAR_JOIN×1、AUDIT_TIME×1 |
| M05 | 那京东呢？ | 1 | 0 | 0/8 | — | — |
| S14 | 2026年4月预售订单和非预售订单的客单价对比 | 1 | 0 | 0/9 | DIALECT×1 | COUNT_STAR_JOIN×1 |
| P04 | 找出2026年4月退款率最高的2个一级类目，并分析主要退 | 0 | 0 | 7/55 | DIALECT×8、COLUMN×2 | — |
| P12 | 对比2026年4月和去年同期的新客占比与复购率 | 0 | 1 | 1/44 | COLUMN×2 | — |
| P10 | 计算2026年4月的毛利和毛利率，并按一级类目拆分 | 0 | 3 | 0/19 | COLUMN×1 | — |

线索含义：
- `ADDR_REGION`：大区按收货地址取，口径要求按店铺归属（dim_shop.region_id）
- `COUNT_STAR_JOIN`：COUNT(*) 跨一对多 join，计数被放大
- `AUDIT_TIME`：用了审计时间 created_time/created_at 做业务时间过滤
- `DAILY_SUMMARY`：用了日汇总表（口径或粒度可能不符）
