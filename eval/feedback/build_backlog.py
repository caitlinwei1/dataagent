"""Turn eval traces into a semantic-asset backlog (消费信号 → 需求池).

Reads one or more results.jsonl (one line per question, keyed by conversation_id)
plus questions.jsonl, and:
  1. collects signals: wrong answers (EX false), empty results, blocked SQL steps,
     blind retries (identical SQL generated again), error classes;
  2. merges signals by question family (4 parameter variants of one template are
     the same need, retries of one question are not separate needs);
  3. tags each family with cheap SQL heuristics that point at an asset gap;
  4. ranks by how many independent questions (across configs) are affected.

Usage: python3 -I eval/feedback/build_backlog.py QUESTIONS.jsonl RUN1/results.jsonl [RUN2/results.jsonl ...] > backlog.md
"""
import collections
import json
import re
import sys

TAGS = [
    ("ADDR_REGION", lambda s: "order_address" in s and "region" in s,
     "大区按收货地址取，口径要求按店铺归属（dim_shop.region_id）"),
    ("COUNT_STAR_JOIN", lambda s: re.search(r"count\(\*\)", s) and " join " in s and "distinct" not in s,
     "COUNT(*) 跨一对多 join，计数被放大"),
    ("AUDIT_TIME", lambda s: re.search(r"\bcreated_(time|at)\b", s) is not None,
     "用了审计时间 created_time/created_at 做业务时间过滤"),
    ("DAILY_SUMMARY", lambda s: "trd_daily_shop_sales" in s or "trd_daily_sku_sales" in s,
     "用了日汇总表（口径或粒度可能不符）"),
]


def norm(sql):
    return re.sub(r"\s+", " ", (sql or "").strip().lower())


def main():
    qpath, runs = sys.argv[1], sys.argv[2:]
    questions = {q["id"]: q for q in map(json.loads, open(qpath, encoding="utf-8"))}
    fam = collections.defaultdict(lambda: {"wrong": [], "empty": [], "dup": 0, "attempts": 0,
                                           "tags": collections.Counter(), "classes": collections.Counter()})
    totals = collections.Counter()
    for path in runs:
        cfg = path.rstrip("/").split("/")[-2]
        for r in map(json.loads, open(path, encoding="utf-8")):
            f = fam[r["id"].rsplit("-", 1)[0]]
            gen = r.get("sql_generated") or []
            dup = len(gen) - len({norm(s) for s in gen})
            f["dup"] += dup
            f["attempts"] += r.get("sql_attempts") or 0
            totals["attempts"] += r.get("sql_attempts") or 0
            totals["dup"] += dup
            for c in r.get("error_classes") or []:
                f["classes"][c] += 1
            res = r.get("result")
            if isinstance(res, dict) and res.get("data") == []:
                f["empty"].append(f"{cfg}:{r['id']}")
            if r.get("ex") is False:
                totals["wrong"] += 1
                f["wrong"].append(f"{cfg}:{r['id']}")
                s = norm(r.get("final_sql"))
                for name, test, _ in TAGS:
                    if test(s):
                        f["tags"][name] += 1
    ranked = sorted(((k, v) for k, v in fam.items() if v["wrong"] or v["empty"] or v["dup"]),
                    key=lambda kv: (-len(kv[1]["wrong"]), -kv[1]["dup"], kv[0]))
    print(f"# 需求池（由评测 trace 自动归并）\n\n来源：{', '.join(runs)}\n")
    print(f"- SQL 生成共 {totals['attempts']} 次，其中与本题前一次**完全相同**的重试 {totals['dup']} 次")
    print(f"- 错答 {totals['wrong']} 条，归并到 {sum(1 for _, v in ranked if v['wrong'])} 个题族\n")
    print("| 题族 | 例题 | 错答 | 空结果 | 原样重试 / 总尝试 | 错误类 | SQL 线索 |")
    print("|---|---|---|---|---|---|---|")
    for k, v in ranked:
        ex = next((q["question"] for q in questions.values() if q["id"].rsplit("-", 1)[0] == k), "")
        tags = "、".join(f"{t}×{n}" for t, n in v["tags"].most_common()) or "—"
        cls = "、".join(f"{c}×{n}" for c, n in v["classes"].most_common()) or "—"
        print(f"| {k} | {ex[:28]} | {len(v['wrong'])} | {len(v['empty'])} | {v['dup']}/{v['attempts']} | {cls} | {tags} |")
    print("\n线索含义：")
    for name, _, desc in TAGS:
        print(f"- `{name}`：{desc}")


if __name__ == "__main__":
    main()
