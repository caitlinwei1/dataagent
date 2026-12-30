"""Re-run stored gold SQL against a database and compare with the stored rows (data-version regression check).

Usage: python3 eval/nl2sql/check_gold.py [--db gbi_ecommerce_v3] [--file eval/nl2sql/questions.jsonl]
Exit code 1 when any stored answer no longer holds.
"""
import argparse
import json
import os
import subprocess
import sys
from collections import Counter
from concurrent.futures import ThreadPoolExecutor

HERE = os.path.dirname(os.path.abspath(__file__))


def mysql(db, sql):
    r = subprocess.run(["docker", "exec", "-i", "data-agent-mysql-datasource", "mysql", "--default-character-set=utf8mb4",
                        "-uroot", "-proot", "-B", db], input=sql + ";", capture_output=True, text=True)
    if r.returncode != 0:
        raise RuntimeError(r.stderr.strip() + "\n" + sql)
    lines = r.stdout.splitlines()
    return (lines[0].split("\t"), [x.split("\t") for x in lines[1:]]) if lines else ([], [])


def check(db, rec):
    bad = []
    for sql_key, rows_key in (("gold_sql", "gold_rows"), ("wrong_sql", "wrong_rows")):
        if rec.get(sql_key):
            rows = mysql(db, rec[sql_key])[1]
            want = [[str(v) for v in r] for r in rec[rows_key]]
            if Counter(map(tuple, rows)) != Counter(map(tuple, want)):
                bad.append((rec["id"], sql_key, want[:2], rows[:2]))
    if rec.get("key_sql"):
        got = float(mysql(db, rec["key_sql"])[1][0][0])
        if abs(got - rec["key_value"]) > 1e-6:
            bad.append((rec["id"], "key_sql", rec["key_value"], got))
    return bad


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--db", default="gbi_ecommerce")
    ap.add_argument("--file", default=os.path.join(HERE, "questions.jsonl"))
    a = ap.parse_args()
    recs = [json.loads(x) for x in open(a.file, encoding="utf-8")]
    with ThreadPoolExecutor(4) as ex:
        bad = [b for r in ex.map(lambda x: check(a.db, x), recs) for b in r]
    print(f"{a.db}: {len(recs)} questions, {sum(1 for r in recs if r.get('gold_sql') or r.get('key_sql'))} with SQL, {len(bad)} mismatches")
    for b in bad[:20]:
        print("  ", *b)
    sys.exit(bool(bad))


if __name__ == "__main__":
    main()
