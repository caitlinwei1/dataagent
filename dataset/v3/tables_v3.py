"""v3 = v2 (86 tables, unchanged) + the 5 tables below + KRW/JPY rows in dim_currency / fin_exchange_rate.

Nothing in v2 is updated or deleted, so every v2 gold answer must stay valid (eval/nl2sql/check_gold.py).
"""
D1, D2, D3 = "合作方与合同", "商品", "数据治理"

TABLES_V3 = [
    dict(name="crm_partner", domain=D1, ablate=False, comment="合作方主数据：一个法人主体在一种合作角色下一行，同一集团可能同时是供应商和承运商", cols=[
        "id id 合作方ID",
        "partner_name l 合作方全称（法人名称）",
        "short_name s 简称",
        "partner_role s 合作角色：BRAND_OWNER品牌方/SUPPLIER供应商/CARRIER承运商/MCN直播机构",
        "country s 注册国家",
        "partner_status s 合作状态：ACTIVE合作中/SUSPENDED暂停/TERMINATED已终止",
        "first_coop_date dt 首次合作日期",
        "brand_id b 对应品牌ID，仅品牌方有值 ->prd_brand.id",
        "supplier_id b 对应供应商ID，仅供应商有值 ->scm_supplier.id",
        "carrier_id b 对应承运商ID，仅承运商有值 ->tms_carrier.id",
    ]),
    dict(name="crm_contract", domain=D1, ablate=False, comment="合作合同：一份合同一行，金额是合同原币，未折算人民币", cols=[
        "id id 合同ID",
        "contract_no s 合同编号",
        "partner_id b 合作方ID ->crm_partner.id",
        "contract_type s 合同类型：PURCHASE采购框架/SERVICE代运营服务/LOGISTICS物流/LIVE直播推广",
        "currency_code s 合同币种，与金额字段配套使用 ->dim_currency.code",
        "amount_incl_tax d 含税合同金额（合同原币）",
        "amount_excl_tax d 不含税合同金额（合同原币）",
        "tax_rate r 税率",
        "signed_at dt 签约日期",
        "start_date dt 生效日期",
        "end_date dt 到期日期",
        "contract_status s 合同状态：ACTIVE履行中/EXPIRED已到期/TERMINATED提前终止",
    ]),
    dict(name="prd_channel_listing", domain=D2, ablate=False, comment="商品平台在架现状：一个SKU在一个店铺一行", cols=[
        "id id 记录ID",
        "sku_id b SKU ID ->prd_sku.id",
        "shop_id b 店铺ID ->dim_shop.id",
        "platform_id b 平台ID ->dim_platform.id",
        "platform_listing_status s 平台原始状态，各平台编码不同，不能跨平台比较",
        "listing_status s 统一在架状态：ONLINE在架/OFFLINE下架/AUDITING审核中",
        "listed_date dt 首次上架日期",
    ]),
    dict(name="dim_value_alias", domain=D3, ablate=False, comment="取值别名表：把用户的叫法对应到库里的标准取值", cols=[
        "id id 记录ID",
        "ref_table s 标准取值所在表",
        "ref_column s 标准取值所在字段",
        "std_value s 库里的标准取值",
        "alias s 用户叫法",
        "alias_type s 别名类型：SHORT简称/FORMER曾用名/EN英文名/SPOKEN口语",
    ]),
    dict(name="etl_table_status", domain=D3, ablate=False, comment="数据表同步状态：每张T+1表当前可用到哪一天", cols=[
        "table_name s 表名（主键）",
        "ready_until dt 数据完整可用的最后一天",
        "sync_status s 同步状态：READY已就绪/SYNCING同步中/FAILED失败",
        "covered_from dt 数据覆盖的第一天",
        "checked_at ts 状态更新时间",
    ]),
]

ALIASES = [  # ref_table, ref_column, std_value, alias, type  (all invented)
    ("prd_brand", "name", "曜石", "Obsidian", "EN"), ("prd_brand", "name", "曜石", "耀石", "SPOKEN"),
    ("prd_brand", "name", "星屿", "星屿科技", "FORMER"), ("prd_brand", "name", "星屿", "Isle", "EN"),
    ("prd_brand", "name", "青岚", "Qinglan", "EN"), ("prd_brand", "name", "青岚", "青岚美妆", "SHORT"),
    ("prd_brand", "name", "栖木", "Perch", "EN"), ("prd_brand", "name", "禾川", "禾川优选", "FORMER"),
    ("prd_brand", "name", "朵朵熊", "熊熊", "SPOKEN"), ("prd_brand", "name", "朵朵熊", "Dodobear", "EN"),
    ("prd_brand", "name", "北纬", "North30", "EN"), ("prd_brand", "name", "澄野", "Chengye", "EN"),
    ("dim_platform", "name", "天猫", "猫超", "SPOKEN"), ("dim_platform", "name", "天猫", "Tmall", "EN"),
    ("dim_platform", "name", "京东", "狗东", "SPOKEN"), ("dim_platform", "name", "京东", "JD", "EN"),
    ("dim_platform", "name", "抖音", "抖店", "SPOKEN"), ("dim_platform", "name", "自营商城", "官网", "SPOKEN"),
    ("mkt_channel", "name", "小红书", "红书", "SPOKEN"), ("mkt_channel", "name", "小红书", "RED", "EN"),
    ("tms_carrier", "name", "京东物流", "京东快递", "SPOKEN"), ("tms_carrier", "name", "顺丰", "SF", "EN"),
]

TERMS_V3 = [
    dict(term="合同金额", synonyms=["签约金额", "合同额"], description="crm_contract 里的金额是合同原币。跨合同比较或加总必须先乘签约日汇率 fin_exchange_rate.rate_to_cny（rate_date=signed_at，币种相同）折成人民币。含税用 amount_incl_tax，不含税用 amount_excl_tax；用户没说含税还是不含税时要问清楚。"),
    dict(term="在架商品数", synonyms=["在架SKU数", "在售链接数"], description="COUNT(DISTINCT prd_channel_listing.sku_id)，listing_status='ONLINE'，按平台统计时关联 dim_platform。"),
    dict(term="合作方", synonyms=["合作伙伴", "合作单位"], description="crm_partner。同一个简称可能对应多个角色：问合同或采购看供应商主体，问配送时效看承运商主体，回答要写明用的是哪个主体。"),
    dict(term="数据可用日期", synonyms=["数据更新到哪天", "同步状态"], description="etl_table_status.ready_until。问的日期晚于 ready_until 时，结果是“数据未就绪”，不是 0；早于 covered_from 是“没有覆盖”。"),
]
