# 面试讲稿

目的：让简历上每一条都能讲清楚"原来有什么问题 → 发现的 bad case 和根因 → 怎么解决的 → 效果从多少到多少"，再加上为什么这么做、其他方案、难点和追问。

和已有文档的关系：`docs/design/stepN-*.md` 是每一步的完整设计记录；`docs/resume-map.md` 是简历逐条的简表。这里是**按面试顺序重新组织的讲稿**，每条都指到具体的类和方法，并标出哪些数字是实测、哪些是占位。

## 怎么用

1. 先背 [00 架构一页纸](00-architecture.md)：第 0 节是"业务和数据从哪来 → agent 为什么这么设计"（以宝尊为原型），然后能 2 分钟讲完一次请求从入口到报告。
2. 每条讲稿先背"一句话讲法"，再看 bad case 表，最后过一遍追问。
3. 打开代码对着看：每条第 3 节列了文件和方法，至少把 `TableRecallService.rank/fuse`、`SqlGuard.check`、`HumanFeedbackNode.decide`、`DockerCodePoolExecutorService.createHostConfig/currentRunOnly`、`ReportAssembler.assemble` 这 5 处读一遍。
4. 看 [99 缺口表](99-gaps.md)，知道哪些话不能说满。

## 目录

| # | 简历要点 | 讲稿 | 主要 bad case |
|---|---|---|---|
| 00 | 整体架构 | [00-architecture.md](00-architecture.md) | — |
| 01 | Schema 召回，180 题 Recall@5 | [01-schema-recall.md](01-schema-recall.md) | 上游召回不看问题；关联表 v1 掉 13 点；口径被软删除 |
| 02 | 6 类 StateGraph 节点 | [02-stategraph-nodes.md](02-stategraph-nodes.md) | `"END"` vs `"__END__"`；计数器共用；降级标志不归零 |
| 03 | HITL 计划审核 + threadId 恢复 + 最多 3 次 | [03-hitl.md](03-hitl.md) | 重启后恢复无输出；驳回意见丢失 |
| 04 | SQL 生成 + 4 道校验 + 错误分类 | [04-sql-generation-guard.md](04-sql-generation-guard.md) | P01 连续 10 次写 `2026-02-29`；MySQL 1370；类目层级 |
| 05 | Python Docker 沙箱 + 降级 | [05-python-sandbox.md](05-python-sandbox.md) | CPU 1.99 核；跨任务输出泄漏 7/8 |
| 06 | ECharts + Markdown 报告，OpenAPI | [06-report-openapi.md](06-report-openapi.md) | R07 把 -50% 写成 +0.74%；R25 空数据写出完整报告 |
| 07 | 320 题评测集 + 三项指标 | [07-eval-and-metrics.md](07-eval-and-metrics.md) | 13 道错题按口径分类 |
| 08 | 多数据源 / Turbo·Mix / 混合部署 | [08-datasources-modes-hybrid.md](08-datasources-modes-hybrid.md) | 思考开关没发出去（108 s）；ThreadLocal 换线程丢失 |
| 09 | RuoYi 网关、鉴权、数据权限 | [09-ruoyi-security.md](09-ruoyi-security.md) | 召回后过滤仍被证据绕过；`switchIfEmpty` 坑 |
| 10 | 落到宝尊：七个业务难点，问题在哪、方案对比、修复前后 | [10-baozun-scenario.md](10-baozun-scenario.md) | 收入口径取错月份（已修）；校验无上限（已修流程）；计划与校验锁死（已修流程，归因质量未修） |
| 11 | B4/B5/B6 跑完但答案错：逐节点根因 | [11-b4-b6-root-cause.md](11-b4-b6-root-cause.md) | 精选静默丢表；枚举值被当过滤条件；汇总表口径藏住根因；重名列互相覆盖 |
| 12 | 借鉴语义层：口径合约、品牌/角色口径、汇总对账、报告证据台账 | [12-semantic-layer.md](12-semantic-layer.md) | 模型连续 3 次不听口径提示；口径套到诊断步骤；B8 品牌合同口径；B10 汇总表一半是关单 |
| 13 | **核心难点**：指标有歧义、表关系复杂、数据不可信 → 能执行、能解释、能复核；三类失败（选错表、理解错指标、join 错粒度）+ 新做的粒度校验和口径钉表 | [13-wrong-table-metric-grain.md](13-wrong-table-metric-grain.md) | 订单金额 join 明细放大 95%~103%；目标表只按店铺关联放大 23 倍；日汇总表直接排名；月环比按日分组 |
| 14 | **面试题库**：每条要点的主问题、追问和完整答案，数字按 holdout 更新 | [14-qa-bank.md](14-qa-bank.md) | — |
| 99 | 缺口表 | [99-gaps.md](99-gaps.md) | — |

## 被问"最难的地方是什么"

讲 [13](13-wrong-table-metric-grain.md)：先 30 秒的一句话，再按"三个不 → 三个能"的表展开，挑 join 错粒度那节讲细（有实测放大倍数、有算法、有误报数字、有没解决的）。

## 1 分钟自我介绍版（2026-12-08 更新，数字见 14 附录）

> 我复现了阿里云析言 GBI 的企业问数链路，背景是宝尊这类品牌电商代运营公司，86 张表。底座是开源的 Spring AI Alibaba DataAgent，图的骨架是借的，我建了数据集和三套评测集，改了召回、SQL 校验、人工审核、沙箱、报告。
> 做下来最大的体会是：难的不是把 SQL 写出来，而是 SQL 能跑、数却是错的。错误落在三类：选错表、理解错指标、join 错粒度，所以后半段做的是 SQL 前后的确定性检查：口径合约、粒度校验、汇总对账、报告数字找出处。
> 结果：选表 Recall@5 5.6% → 86.2%；128 道保留题上 SQL 执行成功率 97.1% → 100%、选表类报错 23 → 0；EX 73.1%，主要差在口径和类目层级，这是下一步。

## 必背数字

已移到 [14 面试题库的附录](14-qa-bank.md#附必背数字2026-12-08-更新)，按 2026-11-29 holdout 更新，每个数标了来源（holdout / 配对 / 离线 / 开发例子）。

## 下一步

先用 [14 题库](14-qa-bank.md) 自测一遍，再做 2~3 轮模拟面试：每轮挑 3 条，面试官角度连续追问 5 层，记录答不上来的点回填到对应讲稿的"追问"一节。
