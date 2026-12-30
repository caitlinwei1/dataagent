"""Build dataset v3 (see tables_v3.py): DDL for all 91 tables, seed rows of the new tables, merged metadata.

Usage: python3 dataset/v3/build_v3.py <outdir>     (needs dataset/metadata/glossary.json of v2)
Writes <outdir>/{mysql,pg}_ddl.sql, {mysql,pg}_seed.sql and dataset/v3/metadata/ (input of setup_agent.py --meta).
All partner names, contracts and amounts are generated from a fixed seed.
"""
import json
import os
import random
import shutil
import sys
from datetime import date, datetime, timedelta
from decimal import Decimal, ROUND_HALF_UP

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path[:0] = [HERE, os.path.dirname(HERE)]
import build_schema as bs  # noqa: E402
from tables_v3 import ALIASES, TABLES_V3, TERMS_V3  # noqa: E402

DB = "gbi_ecommerce_v3"
R = random.Random(20261230)
START, END = date(2024, 11, 1), date(2026, 10, 31)
FX = {"KRW": 0.0051, "JPY": 0.047}          # added currencies; USD / HKD already exist in v2
FX_BASE = {"CNY": 1.0, "USD": 7.15, "HKD": 0.915, **FX}
BRANDS = ["曜石", "星屿", "青岚", "栖木", "禾川", "朵朵熊", "北纬", "澄野"]
BRAND_COUNTRY = ["中国", "中国", "法国", "日本", "中国", "美国", "美国", "意大利"]
TP_BRANDS = {1, 3, 6, 8}
SHOP_BRAND = {1: (1, 1), 2: (2, 1), 3: (1, 4), 4: (1, 3), 5: (3, 3), 6: (2, 5), 7: (3, 2), 8: (1, 6), 9: (2, 6),
              10: (4, 7), 11: (1, 7), 12: (3, 8)}     # shop_id -> (platform_id, brand_id), same as gen_seed.SHOPS
RAW_STATUS = {1: ("onsale", "instock", "pending"), 2: ("1", "2", "0"), 3: ("ONLINE", "BANNED", "REVIEW"), 4: ("上架", "下架", "待审")}


def money(x):
    return Decimal(str(x)).quantize(Decimal("0.01"), rounding=ROUND_HALF_UP)


def lit(v):
    if v is None:
        return "NULL"
    if isinstance(v, (int, float, Decimal)):
        return str(v)
    return "'" + str(v).replace("'", "''") + "'"


def insert(table, cols, rows):
    out = []
    for i in range(0, len(rows), 1000):
        out.append(f"INSERT INTO {table} ({','.join(cols)}) VALUES\n" +
                   ",\n".join("(" + ",".join(map(lit, r)) + ")" for r in rows[i:i + 1000]) + ";\n")
    return "".join(out)


def rand_day(a=START, b=END):
    return a + timedelta(days=R.randrange((b - a).days + 1))


def partners():
    rows = []

    def add(name, short, role, country, status="ACTIVE", brand=None, supplier=None, carrier=None):
        rows.append([len(rows) + 1, name, short, role, country, status, rand_day(date(2019, 1, 1), date(2024, 10, 31)), brand, supplier, carrier])

    for i, (b, c) in enumerate(zip(BRANDS, BRAND_COUNTRY), 1):
        add(f"{b}品牌管理有限公司", b, "BRAND_OWNER", c, brand=i)
    countries = ["韩国"] * 5 + ["日本"] * 5 + ["美国"] * 4 + ["中国"] * 11
    for i, c in enumerate(countries, 1):
        if i == 25:                                    # same short name as carrier 5: role ambiguity
            add("极速达供应链有限公司", "极速达", "SUPPLIER", c, supplier=i)
        else:
            add(f"{c}合作供应商{i}号有限公司", f"供应商{i}号", "SUPPLIER", c, R.choice(["ACTIVE"] * 4 + ["SUSPENDED"]), supplier=i)
    for i, n in enumerate(["顺丰", "京东物流", "中通", "圆通", "极速达"], 1):
        add(f"{n}快递服务有限公司", n, "CARRIER", "中国", carrier=i)
    for i in range(1, 11):
        add(f"直播机构{i}号文化传媒有限公司", f"直播机构{i}号", "MCN", "中国", R.choice(["ACTIVE", "ACTIVE", "TERMINATED"]))
    return rows


def contracts(ps):
    rows = []
    cur_of = {"韩国": "KRW", "日本": "JPY", "美国": "USD", "中国": "CNY", "法国": "CNY", "意大利": "CNY"}
    kind = {"SUPPLIER": ("PURCHASE", 0.13, (300_000, 6_000_000)), "BRAND_OWNER": ("SERVICE", 0.06, (200_000, 3_000_000)),
            "CARRIER": ("LOGISTICS", 0.09, (100_000, 1_500_000)), "MCN": ("LIVE", 0.06, (30_000, 600_000))}
    for p in ps:
        role, country = p[3], p[4]
        if role == "BRAND_OWNER" and p[0] not in TP_BRANDS:
            continue                                   # only TP brands pay a service fee
        if role == "CARRIER" and p[2] == "圆通":
            continue                                   # planted EMPTY: a real carrier without any contract
        typ, tax, (lo, hi) = kind[role]
        cur = cur_of[country] if role == "SUPPLIER" else "CNY"
        for _ in range(R.randint(3, 8) if role != "SUPPLIER" else R.randint(6, 14)):
            signed = rand_day()
            incl = money(round(R.uniform(lo, hi) / FX_BASE[cur], -3 if cur in ("KRW", "JPY") else -2))
            excl = money(incl / Decimal(str(1 + tax)))
            start = signed + timedelta(days=R.randint(1, 30))
            end = start + timedelta(days=R.choice([180, 365, 365, 730]))
            st = "TERMINATED" if R.random() < 0.06 else ("EXPIRED" if end < END else "ACTIVE")
            n = len(rows) + 1
            rows.append([n, f"HT{signed:%Y%m}{n:04d}", p[0], typ, cur, incl, excl, tax, signed, start, end, st])
    return rows


def listings(sku_brand):
    rows = []
    for sku, brand, on_sale, launch in sku_brand:
        for shop, (plat, b) in SHOP_BRAND.items():
            if b != brand:
                continue
            k = R.choices([0, 1, 2], weights=[80, 14, 6] if on_sale else [0, 100, 0])[0]
            listed = min(max(launch, date(2022, 1, 1)) + timedelta(days=R.randint(0, 60)), END)
            rows.append([len(rows) + 1, sku, shop, plat, RAW_STATUS[plat][k], ("ONLINE", "OFFLINE", "AUDITING")[k], listed])
    return rows


def sku_brands(seed_file):
    """(sku_id, brand_id, on_sale, launch_date), read from the v2 MySQL seed so both dialects match."""
    def rows(table):
        for block in open(seed_file, encoding="utf-8").read().split(f"INSERT INTO `{table}` ")[1:]:
            head, body = block.split(" VALUES\n", 1)
            cols = head.strip("()").replace("`", "").split(",")
            for line in body.split(";\n", 1)[0].split(",\n"):
                yield dict(zip(cols, [x.strip("'") for x in line[1:-1].split(",")]))
    spu = {r["id"]: (int(r["brand_id"]), date.fromisoformat(r["launch_date"])) for r in rows("prd_spu")}
    return [(int(r["id"]), *spu[r["spu_id"]][:1], r["status"] == "ON_SALE", spu[r["spu_id"]][1]) for r in rows("prd_sku")]


def main():
    out = sys.argv[1]
    os.makedirs(out, exist_ok=True)
    base = list(bs.TABLES)
    for t in TABLES_V3:
        bs.EXTRA[t["name"]] = []
    bs.TABLES[:] = base + TABLES_V3
    bs.DB_OF = {False: DB, True: DB}
    n = str(len(bs.TABLES))
    open(os.path.join(out, "mysql_ddl.sql"), "w").write(bs.ddl(False).replace("86 tables", n + " tables"))
    open(os.path.join(out, "pg_ddl.sql"), "w").write(bs.ddl_pg(False).replace("86 tables", n + " tables"))

    ps = partners()
    cs = contracts(ps)
    ls = listings(sku_brands(os.path.join(out, "base_mysql.sql")))
    now = datetime(2026, 11, 1, 6, 0)
    status = [["mkt_ad_spend", date(2026, 10, 30), "SYNCING", START, now], ["mkt_traffic_daily", date(2026, 10, 30), "SYNCING", START, now],
              ["trd_daily_shop_sales", END, "READY", START, now], ["trd_daily_sku_sales", END, "READY", START, now],
              ["wms_inventory_snapshot", END, "READY", date(2026, 8, 1), now]]
    data = dict(crm_partner=ps, crm_contract=cs, prd_channel_listing=ls,
                dim_value_alias=[[i, *a] for i, a in enumerate(ALIASES, 1)], etl_table_status=status)
    sql = insert("dim_currency", ["code", "name"], [["KRW", "韩元"], ["JPY", "日元"]])
    fx, k = [], 2190                                    # v2 ends at id 2190
    for i in range((END - START).days + 1):
        for c, b in FX.items():
            k += 1
            fx.append([k, START + timedelta(days=i), c, round(b * (1 + R.uniform(-0.01, 0.01)), 6)])
    sql += insert("fin_exchange_rate", ["id", "rate_date", "currency_code", "rate_to_cny"], fx)
    for t in TABLES_V3:
        cols = [c["name"] for c in bs.parse(t)[0]]
        core = len(t["cols"])
        filler = {"created_by": "system", "created_time": datetime(2026, 11, 1), "updated_time": datetime(2026, 11, 1), "is_deleted": 0}
        sql += insert(t["name"], cols, [r + [filler[c] for c in cols[core:]] for r in data[t["name"]]])
    open(os.path.join(out, "mysql_seed.sql"), "w").write(sql)
    open(os.path.join(out, "pg_seed.sql"), "w").write(f"SET search_path TO {DB};\n" + sql)

    meta, src = os.path.join(HERE, "metadata"), os.path.join(os.path.dirname(HERE), "metadata")
    os.makedirs(meta, exist_ok=True)
    catalog, rels = [], []
    for t in bs.TABLES:
        cols, fks, pk = bs.parse(t)
        catalog.append(dict(name=t["name"], domain=t["domain"], comment=t["comment"], ablate=t["ablate"], primary_key=pk, columns=cols, foreign_keys=fks))
        rels += fks
    glossary = json.load(open(os.path.join(src, "glossary.json"))) + TERMS_V3
    by = {}
    for _, _, std, alias, _ in ALIASES:
        by.setdefault(std, []).append(alias)
    glossary += [dict(term=f"{std}（别名）", synonyms=a, description=f"用户说 {'、'.join(a)} 时，库里的标准取值是“{std}”。") for std, a in by.items()]
    for name, obj in (("tables", catalog), ("logical_relations", rels), ("glossary", glossary)):
        json.dump(obj, open(os.path.join(meta, name + ".json"), "w"), ensure_ascii=False, indent=1)
    shutil.copy(os.path.join(src, "semantic_model.yaml"), meta)
    print({"tables": len(catalog), "columns": sum(len(c["columns"]) for c in catalog), "fks": len(rels), "terms": len(glossary)},
          {k: len(v) for k, v in data.items()}, "fx", len(fx))


if __name__ == "__main__":
    main()
