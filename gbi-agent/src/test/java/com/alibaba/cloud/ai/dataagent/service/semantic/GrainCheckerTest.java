package com.alibaba.cloud.ai.dataagent.service.semantic;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class GrainCheckerTest {

	static final GrainChecker G = new GrainChecker(TableGrains.load("classpath:gbi/table-grains.yml"),
			Map.of("trd_order", Set.of("id", "pay_amount", "shop_id", "paid_at", "order_status"), "trd_order_item",
					Set.of("id", "order_id", "sku_id", "pay_share", "category_id")));

	static List<GrainChecker.Kind> kinds(String sql, String q) {
		return G.check(sql, q).stream().map(GrainChecker.Violation::kind).toList();
	}

	@Test
	void orderAmountAfterJoiningItemsFansOut() {
		assertThat(kinds("SELECT oi.category_id, SUM(o.pay_amount) FROM trd_order o JOIN trd_order_item oi ON oi.order_id = o.id GROUP BY oi.category_id", null))
			.containsExactly(GrainChecker.Kind.FANOUT);
		// unqualified column resolved through the catalog
		assertThat(kinds("SELECT sku_id, SUM(pay_amount) FROM trd_order JOIN trd_order_item ON trd_order.id = trd_order_item.order_id GROUP BY sku_id", null))
			.containsExactly(GrainChecker.Kind.FANOUT);
		// COUNT(*) counts joined rows, not orders
		assertThat(kinds("SELECT COUNT(*) FROM trd_order o JOIN trd_order_item oi ON oi.order_id = o.id", null))
			.containsExactly(GrainChecker.Kind.FANOUT);
	}

	@Test
	void itemGrainAmountsAndManyToOneJoinsPass() {
		assertThat(kinds("SELECT oi.category_id, SUM(oi.pay_share) FROM trd_order o JOIN trd_order_item oi ON oi.order_id = o.id WHERE o.order_status <> 'CLOSED' GROUP BY oi.category_id", null)).isEmpty();
		assertThat(kinds("SELECT p.name, SUM(o.pay_amount) FROM trd_order o JOIN dim_shop s ON o.shop_id = s.id JOIN dim_platform p ON s.platform_id = p.id GROUP BY p.name", null)).isEmpty();
		assertThat(kinds("SELECT COUNT(DISTINCT o.id) FROM trd_order o JOIN trd_order_item oi ON oi.order_id = o.id", null)).isEmpty();
		// one-to-one by declared second key
		assertThat(kinds("SELECT SUM(o.pay_amount) FROM trd_order o LEFT JOIN trd_presale_order p ON p.order_id = o.id", null)).isEmpty();
	}

	@Test
	void preAggregatedOrSemiJoinedChildPasses() {
		assertThat(kinds("SELECT SUM(o.pay_amount) FROM trd_order o JOIN (SELECT order_id, COUNT(*) n FROM trd_order_item GROUP BY order_id) x ON x.order_id = o.id", null)).isEmpty();
		assertThat(kinds("SELECT SUM(o.pay_amount) FROM trd_order o JOIN (SELECT DISTINCT order_id FROM trd_order_item WHERE category_id = 3) x ON x.order_id = o.id", null)).isEmpty();
		assertThat(kinds("SELECT SUM(o.pay_amount) FROM trd_order o WHERE EXISTS (SELECT 1 FROM trd_order_item oi WHERE oi.order_id = o.id)", null)).isEmpty();
		// a CTE grouped by its join key
		assertThat(kinds("WITH r AS (SELECT order_id, SUM(refund_amount) amt FROM trd_refund GROUP BY order_id) SELECT SUM(o.pay_amount), SUM(r.amt) FROM trd_order o LEFT JOIN r ON r.order_id = o.id", null)).isEmpty();
		// single-row derived table: cross join is fine
		assertThat(kinds("SELECT s.shop_id, SUM(s.paid_amount) / MAX(t.total) FROM trd_daily_shop_sales s CROSS JOIN (SELECT SUM(paid_amount) total FROM trd_daily_shop_sales) t GROUP BY s.shop_id", null)).isEmpty();
	}

	@Test
	void compositeGrainNeedsTheWholeKey() {
		assertThat(kinds("SELECT o.shop_id, SUM(o.pay_amount), SUM(t.target_amount) FROM trd_order o JOIN fin_sales_target t ON t.shop_id = o.shop_id GROUP BY o.shop_id", null))
			.isNotEmpty()
			.containsOnly(GrainChecker.Kind.FANOUT);
		assertThat(kinds("SELECT a.shop_id, a.sales / t.target_amount FROM (SELECT shop_id, SUM(pay_amount) sales FROM trd_order GROUP BY shop_id) a JOIN fin_sales_target t ON t.shop_id = a.shop_id AND t.month_key = '2026-03'", null)).isEmpty();
		assertThat(kinds("SELECT SUM(s.paid_amount) FROM trd_daily_shop_sales s JOIN fin_sales_target t ON t.shop_id = s.shop_id WHERE t.month_key = '2026-03'", null)).isEmpty();
	}

	@Test
	void topNOverDailyRows() {
		String wrong = "SELECT k.sku_code FROM prd_sku k JOIN trd_daily_sku_sales d ON k.id = d.sku_id WHERE d.stat_date >= '2026-04-01' AND d.stat_date < '2026-05-01' ORDER BY d.sales_qty DESC LIMIT 3";
		assertThat(kinds(wrong, null)).containsExactly(GrainChecker.Kind.DETAIL_ROWS);
		// one day pinned: ranking day rows is what was asked
		assertThat(kinds("SELECT k.sku_code FROM prd_sku k JOIN trd_daily_sku_sales d ON k.id = d.sku_id WHERE d.stat_date = '2026-04-01' ORDER BY d.sales_qty DESC LIMIT 3", null)).isEmpty();
		assertThat(kinds("SELECT k.sku_code FROM prd_sku k JOIN trd_daily_sku_sales d ON k.id = d.sku_id WHERE d.stat_date >= '2026-04-01' AND d.stat_date < '2026-05-01' GROUP BY k.sku_code ORDER BY SUM(d.sales_qty) DESC LIMIT 3", null)).isEmpty();
	}

	@Test
	void timeGrainAgainstTheQuestion() {
		String byDay = "SELECT stat_date, SUM(gmv) FROM trd_daily_shop_sales WHERE stat_date >= '2026-02-01' GROUP BY stat_date";
		assertThat(kinds(byDay, "环比上个月变化了多少？")).containsExactly(GrainChecker.Kind.TIME_GRAIN);
		assertThat(kinds(byDay, "3月每天的GMV")).isEmpty();
		assertThat(kinds("SELECT DATE_FORMAT(stat_date, '%Y-%m') m, SUM(gmv) FROM trd_daily_shop_sales GROUP BY m", "环比上个月变化了多少？")).isEmpty();
		assertThat(kinds("SELECT SUM(uv) FROM mkt_traffic_daily WHERE stat_date >= '2026-03-01'", "3月每天的UV是多少")).containsExactly(GrainChecker.Kind.TIME_GRAIN);
		assertThat(kinds("SELECT month_key, SUM(revenue_amount) FROM fin_settlement GROUP BY month_key", "每月收入")).isEmpty();
		// no time word: not checked
		assertThat(kinds(byDay, "2月和3月的GMV")).isEmpty();
	}

	@Test
	void unparsableOrNonEquiIsNotReported() {
		assertThat(G.check("SELEC nonsense", null)).isEmpty();
		assertThat(kinds("SELECT SUM(o.pay_amount) FROM trd_order o JOIN fin_platform_fee f ON o.paid_at BETWEEN f.effective_from AND f.effective_to", null)).isEmpty();
	}

}
