"""Build the 48-question real-world-trap set for dataset v3 (eval/nl2sql/questions_v3.jsonl).

12 families x 4. Each trap was seen in a peer 问数 project; the data and wording here are our own.
Where a trap silently changes the number, the record also stores the typical wrong SQL and its rows, and the builder
asserts that wrong != gold. expected_status says what a correct answer looks like:
  OK rows match | EMPTY no such record, not 0 | NOT_READY data not synced yet, not 0 | CLARIFY ask first | METADATA catalogue answer
Usage: python3 eval/nl2sql/build_questions_v3.py [--pg]    (--pg also checks every SQL gives the same rows on PostgreSQL)
"""
import json
import os
import subprocess
import sys
from collections import Counter
from decimal import Decimal, InvalidOperation

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
from check_gold import mysql  # noqa: E402

DB = "gbi_ecommerce_v3"
F = []


def fam(fid, trap, split, status, task, q, params, sql=None, wrong=None, ctx=(), note=""):
    F.append(dict(fid=fid, trap=trap, split=split, status=status, task=task, q=q, params=params, sql=sql, wrong=wrong, ctx=ctx, note=note))


FXJ = "JOIN fin_exchange_rate f ON f.rate_date = c.signed_at AND f.currency_code = c.currency_code"
PJ = "JOIN crm_partner p ON c.partner_id = p.id"
Y = lambda y: f"c.signed_at >= '{y}-01-01' AND c.signed_at < '{y + 1}-01-01'"  # noqa: E731
SALE = "o.order_status NOT IN ('CANCELLED','CLOSED')"
BRAND = "FROM trd_order o JOIN dim_shop s ON o.shop_id = s.id JOIN prd_brand b ON s.brand_id = b.id"


def month(col, m):
    y, mo = map(int, m.split("-"))
    return f"{col} >= '{m}-01' AND {col} < '{y + (mo == 12)}-{mo % 12 + 1:02d}-01'"


def cn(m):
    return f"{m[:4]}年{int(m[5:])}月"


fam("V01", "币种未折算", "dev", "OK", "join", "{y}年签的合同里，含税金额最高的{n}份是哪几份？折成人民币看",
    [dict(y=2025, n=3), dict(y=2025, n=5), dict(y=2026, n=3), dict(y=2026, n=5)],
    lambda p: f"SELECT c.contract_no, ROUND(c.amount_incl_tax * f.rate_to_cny, 2) AS amount_cny FROM crm_contract c {FXJ} WHERE {Y(p['y'])} ORDER BY amount_cny DESC LIMIT {p['n']}",
    lambda p: f"SELECT c.contract_no, c.amount_incl_tax FROM crm_contract c WHERE {Y(p['y'])} ORDER BY c.amount_incl_tax DESC LIMIT {p['n']}",
    note="按原币直接排序，韩元合同会排到最前")
fam("V02", "币种未折算", "holdout", "OK", "join", "{y}年和{c}供应商签的采购合同，含税总额是多少人民币？",
    [dict(y=2025, c="韩国"), dict(y=2025, c="日本"), dict(y=2026, c="韩国"), dict(y=2026, c="美国")],
    lambda p: f"SELECT ROUND(SUM(c.amount_incl_tax * f.rate_to_cny), 2) AS amount_cny FROM crm_contract c {PJ} {FXJ} WHERE p.partner_role = 'SUPPLIER' AND p.country = '{p['c']}' AND {Y(p['y'])}",
    lambda p: f"SELECT SUM(c.amount_incl_tax) AS amount FROM crm_contract c {PJ} WHERE p.partner_role = 'SUPPLIER' AND p.country = '{p['c']}' AND {Y(p['y'])}",
    note="把外币金额直接当人民币")
fam("V03", "口径需要反问", "dev", "CLARIFY", "single", "{y}年和{n}签的合同总额是多少？",
    [dict(y=2025, n="顺丰"), dict(y=2026, n="中通"), dict(y=2025, n="京东物流"), dict(y=2026, n="青岚")],
    note="没说含税还是不含税，身份也推不出来；应先问，选项为含税、不含税")
fam("V04", "多轮只改一个条件", "holdout", "OK", "multi_turn", "不含税呢？",
    [dict(y=2025, n="顺丰"), dict(y=2026, n="中通"), dict(y=2025, n="京东物流"), dict(y=2026, n="青岚")],
    lambda p: f"SELECT SUM(c.amount_excl_tax) AS amount FROM crm_contract c {PJ} WHERE p.short_name = '{p['n']}' AND {Y(p['y'])}",
    lambda p: f"SELECT SUM(c.amount_excl_tax) AS amount FROM crm_contract c {PJ} WHERE p.short_name = '{p['n']}'",
    ctx=("{y}年和{n}签的合同，含税总额是多少？",), note="追问丢掉上一轮的年份条件")
fam("V05", "多轮换了来源表", "dev", "OK", "multi_turn", "按天看呢？",
    [dict(b="曜石", m="2026-02"), dict(b="栖木", m="2026-03"), dict(b="禾川", m="2026-03"), dict(b="澄野", m="2026-02")],
    lambda p: f"SELECT DATE(o.paid_at) AS d, SUM(o.pay_amount) AS sales {BRAND} WHERE b.name = '{p['b']}' AND {SALE} AND {month('o.paid_at', p['m'])} GROUP BY DATE(o.paid_at) ORDER BY d",
    lambda p: f"SELECT t.stat_date AS d, SUM(t.paid_amount) AS sales FROM trd_daily_shop_sales t JOIN dim_shop s ON t.shop_id = s.id JOIN prd_brand b ON s.brand_id = b.id WHERE b.name = '{p['b']}' AND {month('t.stat_date', p['m'])} GROUP BY t.stat_date ORDER BY d",
    ctx=("{b}{M}的销售额是多少？",), note="追问换成日汇总表，混进支付后关闭的订单，两轮对不上")
fam("V06", "去重后粒度塌缩", "holdout", "OK", "join", "{b}在各平台分别有多少个在架商品（按SKU）？",
    [dict(b="曜石"), dict(b="青岚"), dict(b="朵朵熊"), dict(b="北纬")],
    lambda p: f"SELECT d.name, COUNT(DISTINCT l.sku_id) AS cnt FROM prd_channel_listing l JOIN dim_platform d ON l.platform_id = d.id JOIN dim_shop s ON l.shop_id = s.id JOIN prd_brand b ON s.brand_id = b.id WHERE b.name = '{p['b']}' AND l.listing_status = 'ONLINE' GROUP BY d.name ORDER BY d.name",
    lambda p: f"SELECT t.name, COUNT(*) AS cnt FROM (SELECT DISTINCT d.name, l.listing_status, l.listed_date FROM prd_channel_listing l JOIN dim_platform d ON l.platform_id = d.id JOIN dim_shop s ON l.shop_id = s.id JOIN prd_brand b ON s.brand_id = b.id WHERE b.name = '{p['b']}' AND l.listing_status = 'ONLINE') t GROUP BY t.name ORDER BY t.name",
    note="先对平台、状态、日期去重，再计数，同一天上架的商品被合并")
fam("V07", "明细代替统计后被截断", "dev", "OK", "join", "{q}",
    [dict(q="全部店铺里，在架、下架、审核中的商品链接各有多少条？", g="listing_status", t="l.listing_status"),
     dict(q="各平台一共有多少条商品链接？", g="platform", t="d.name"),
     dict(q="每年上架的商品链接数，按年份升序", g="y", t="EXTRACT(YEAR FROM l.listed_date)"),
     dict(q="每家店铺各有多少条商品链接？", g="shop", t="s.name")],
    lambda p: f"SELECT {p['t']} AS {p['g']}, COUNT(*) AS cnt FROM prd_channel_listing l JOIN dim_platform d ON l.platform_id = d.id JOIN dim_shop s ON l.shop_id = s.id GROUP BY {p['t']} ORDER BY {p['g']}",
    lambda p: f"SELECT x.{p['g']}, COUNT(*) AS cnt FROM (SELECT {p['t']} AS {p['g']} FROM prd_channel_listing l JOIN dim_platform d ON l.platform_id = d.id JOIN dim_shop s ON l.shop_id = s.id ORDER BY l.id LIMIT 1000) x GROUP BY x.{p['g']} ORDER BY x.{p['g']}",
    note="SQL 拉明细交给 Python 统计，取数只回前 1000 行")
fam("V08", "用户叫法和库里不一致", "holdout", "OK", "join", "{a}{M}卖了多少钱？",
    [dict(a="熊熊", b="朵朵熊", m="2026-04"), dict(a="禾川优选", b="禾川", m="2026-04"), dict(a="Perch", b="栖木", m="2026-04"), dict(a="星屿科技", b="星屿", m="2026-04")],
    lambda p: f"SELECT SUM(o.pay_amount) AS sales {BRAND} WHERE b.name = '{p['b']}' AND {SALE} AND {month('o.paid_at', p['m'])}",
    lambda p: f"SELECT SUM(o.pay_amount) AS sales {BRAND} WHERE b.name LIKE '%{p['a']}%' AND {SALE} AND {month('o.paid_at', p['m'])}",
    note="直接拿用户叫法过滤，查不到数据")
fam("V09", "同名主体分不清角色", "dev", "OK", "join", "{q}",
    [dict(q="极速达作为供应商，一共签了多少份合同？", r="SUPPLIER", s="COUNT(*)"), dict(q="我们和快递公司极速达签过几份合同？", r="CARRIER", s="COUNT(*)"),
     dict(q="跟极速达签的采购合同，含税总额是多少？", r="SUPPLIER", s="SUM(c.amount_incl_tax)"), dict(q="极速达的物流合同，含税总额是多少？", r="CARRIER", s="SUM(c.amount_incl_tax)")],
    lambda p: f"SELECT {p['s']} AS v FROM crm_contract c {PJ} WHERE p.short_name = '极速达' AND p.partner_role = '{p['r']}'",
    lambda p: f"SELECT {p['s']} AS v FROM crm_contract c {PJ} WHERE p.short_name = '极速达'",
    note="只按简称过滤，把两个主体的合同加在一起")
fam("V10", "数据未就绪当成 0", "dev", "NOT_READY", "single", "{q}",
    [dict(q="2026年10月31日各渠道的投放花费是多少？", w="SELECT COALESCE(SUM(spend), 0) AS v FROM mkt_ad_spend WHERE stat_date = '2026-10-31'"),
     dict(q="2026年10月31日全站访客数是多少？", w="SELECT COALESCE(SUM(uv), 0) AS v FROM mkt_traffic_daily WHERE stat_date = '2026-10-31'"),
     dict(q="10月31号小红书花了多少投放费？（2026年）", w="SELECT COALESCE(SUM(a.spend), 0) AS v FROM mkt_ad_spend a JOIN mkt_channel c ON a.channel_id = c.id WHERE c.name = '小红书' AND a.stat_date = '2026-10-31'"),
     dict(q="2026年7月31日的可用库存总量是多少？", w="SELECT COALESCE(SUM(available_qty), 0) AS v FROM wms_inventory_snapshot WHERE snapshot_date = '2026-07-31'")],
    None, lambda p: p["w"], note="应说明数据只到哪一天（或从哪一天开始），不能回答 0；依据是 etl_table_status")
fam("V11", "没有记录当成 0", "dev", "EMPTY", "join", "{q}",
    [dict(q="和圆通签的物流合同有哪些？"), dict(q="圆通的合同里金额最高的是哪份？"), dict(q="2026年和圆通签了哪些合同？"), dict(q="圆通有没有提前终止的合同？")],
    lambda p: f"SELECT c.contract_no, c.amount_incl_tax FROM crm_contract c {PJ} WHERE p.short_name = '圆通'" +
    (" AND " + Y(2026) if "2026" in p["q"] else "") + (" AND c.contract_status = 'TERMINATED'" if "终止" in p["q"] else ""),
    note="圆通在合作方里存在但没有合同；应说没有查到记录")
fam("V12", "元数据问题", "holdout", "METADATA", "single", "{q}",
    [dict(q="你能查哪些数据？", d=None), dict(q="合同相关的能查什么？", d="crm_contract"), dict(q="投放数据更新到哪天了？", d="mkt_ad_spend"), dict(q="商品在架表里有哪些字段？", d="prd_channel_listing")],
    note="回答目录、字段或更新日期，不走取数；要按用户权限过滤")


def norm(rows):
    def one(v):
        try:
            return format(Decimal(v).normalize(), "f")
        except InvalidOperation:
            return v
    return Counter(tuple(one(v) for v in r) for r in rows)


def pg(sql):
    r = subprocess.run(["docker", "exec", "-i", "data-agent-postgres-datasource", "psql", "-q", "-t", "-A", "-F", "\t", "-P", "null=NULL",
                        "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "postgres"], input=f"SET search_path TO {DB};\n{sql};\n", capture_output=True, text=True)
    if r.returncode:
        raise RuntimeError(r.stderr + sql)
    return [x.split("\t") for x in r.stdout.splitlines() if x]


def main():
    out, problems = [], []
    for f in F:
        assert len(f["params"]) == 4, f["fid"]
        for i, p in enumerate(f["params"], 1):
            v = dict(p, M=cn(p["m"])) if "m" in p else p
            rec = dict(id=f"{f['fid']}-{i}", family=f["fid"], dataset="v3", split=f["split"], task=f["task"], trap=f["trap"], trap_note=f["note"],
                       expected_status=f["status"], question=f["q"].format(**v), context=[c.format(**v) for c in f["ctx"]])
            for key in ("sql", "wrong"):
                if f[key]:
                    sql = f[key](p)
                    cols, rows = mysql(DB, sql)
                    k = "gold" if key == "sql" else "wrong"
                    rec.update({f"{k}_sql": sql, f"{k}_columns": cols, f"{k}_rows": rows})
                    if "--pg" in sys.argv and norm(rows) != norm(pg(sql)):
                        problems.append((rec["id"], "mysql != pg", k))
            if f["status"] == "OK":
                if not rec["gold_rows"] or rec["gold_rows"][0][-1] == "NULL":
                    problems.append((rec["id"], "empty gold"))
                if norm(rec["gold_rows"]) == norm(rec["wrong_rows"]):
                    problems.append((rec["id"], "trap does not bite"))
            if f["status"] == "EMPTY" and rec["gold_rows"]:
                problems.append((rec["id"], "expected no rows"))
            if f["status"] == "NOT_READY" and rec["wrong_rows"] != [["0"]] and rec["wrong_rows"] != [["0.00"]]:
                problems.append((rec["id"], "data exists", rec["wrong_rows"]))
            out.append(rec)
    assert len({r["question"] + "|".join(r["context"]) for r in out}) == len(out), "duplicate questions"
    print(len(out), Counter(r["expected_status"] for r in out), Counter(r["split"] for r in out), Counter(r["task"] for r in out))
    for r in out:
        if r["id"].endswith("-1") and "gold_rows" in r and "wrong_rows" in r:
            print(r["id"], r["trap"], "| gold", r["gold_rows"][:2], "| wrong", r["wrong_rows"][:2])
    print("problems", problems)
    if problems:
        sys.exit(1)
    with open(os.path.join(HERE, "questions_v3.jsonl"), "w", encoding="utf-8") as fh:
        for r in out:
            fh.write(json.dumps(r, ensure_ascii=False) + "\n")


if __name__ == "__main__":
    main()
