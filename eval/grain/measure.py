"""Run each wrong / right pair of eval/grain/cases.jsonl on the loaded MySQL dataset and record how far the wrong SQL
is off. No model calls. Usage: python3 eval/grain/measure.py [mysql container]  -> results/grain/impact.json

Numbers are on the current dataset (v2). sample40 runs were recorded on v1, so the absolute values differ from those
runs; the point is the size of the grain error on the same data, with only the grain changed between the two SQLs."""
import json, subprocess, sys, decimal
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
CONTAINER = sys.argv[1] if len(sys.argv) > 1 else "data-agent-mysql-datasource"


def run(sql):
    p = subprocess.run(["docker", "exec", "-i", CONTAINER, "mysql", "--default-character-set=utf8mb4", "-uroot",
                        "-proot", "gbi_ecommerce", "--batch", "--raw"], input=sql + ";", capture_output=True, text=True)
    if p.returncode:
        raise RuntimeError(p.stderr)
    lines = [l.split("\t") for l in p.stdout.strip().splitlines()]
    return lines[0] if lines else [], lines[1:]


def num(x):
    try:
        return decimal.Decimal(x)
    except Exception:
        return None


def numeric_total(rows, col):
    vals = [num(r[col]) for r in rows if col < len(r)]
    vals = [v for v in vals if v is not None]
    return sum(vals) if vals else None


def first_numeric_col(head, rows):
    for i in range(len(head)):
        if rows and all(num(r[i]) is not None for r in rows):
            return i
    return None


out = []
for line in (ROOT / "eval/grain/cases.jsonl").read_text().splitlines():
    c = json.loads(line)
    if c.get("measure") is False:
        continue
    hw, rw = run(c["wrong_sql"])
    hr, rr = run(c["right_sql"])
    item = {"id": c["id"], "source": c["source"], "kind": c["kind"], "rows_wrong": len(rw), "rows_right": len(rr)}
    if c["kind"] == "FANOUT":
        # compare the first measure column of the right SQL with the same column position of the wrong SQL
        col = None
        for i, h in enumerate(hr):
            if rr and all(num(r[i]) is not None for r in rr) and not (h.lower() == "id" or h.lower().endswith("_id")) and h.lower() != "name":
                col = i
                break
        tw, tr = numeric_total(rw, col), numeric_total(rr, col)
        item.update({"measure": hr[col] if col is not None else None, "total_wrong": str(tw), "total_right": str(tr),
                     "inflation_pct": None if not tr else round(float((tw - tr) / tr * 100), 2)})
        # per-group: rows where the wrong value differs
        rmap = {tuple(r[:col]): r[col] for r in rr} if col else {}
        diffs = []
        for r in rw:
            k = tuple(r[:col]) if col else ()
            if k in rmap and num(rmap[k]) is not None and num(r[col]) is not None and num(rmap[k]) != 0:
                diffs.append(float((num(r[col]) - num(rmap[k])) / num(rmap[k]) * 100))
        if diffs:
            item["groups_compared"] = len(diffs)
            item["groups_inflated"] = sum(1 for d in diffs if abs(d) > 0.01)
            item["max_group_inflation_pct"] = round(max(diffs), 2)
        item["sample_wrong"] = rw[:3]
        item["sample_right"] = rr[:3]
    else:
        item["wrong"] = rw[:5]
        item["right"] = rr[:5]
        if c["kind"] == "DETAIL_ROWS":
            item["overlap_of_top"] = len({tuple(r) for r in rw} & {tuple(r) for r in rr})
    item["note"] = c.get("note")
    out.append(item)
    print(json.dumps({k: v for k, v in item.items() if not k.startswith("sample") and k not in ("wrong", "right")},
                     ensure_ascii=False))

dst = ROOT / "results/grain/impact.json"
dst.parent.mkdir(parents=True, exist_ok=True)
dst.write_text(json.dumps(out, ensure_ascii=False, indent=1))
