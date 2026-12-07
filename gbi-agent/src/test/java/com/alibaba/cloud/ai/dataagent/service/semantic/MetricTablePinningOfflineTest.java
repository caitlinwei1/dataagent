package com.alibaba.cloud.ai.dataagent.service.semantic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.util.TablesNamesFinder;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 选错表, offline: for every gold question that names a contracted metric, are the tables the contract pins really the
 * ones the gold SQL reads? A pinned table outside the gold SQL is noise in the schema (or a wrong contract); a gold
 * question that needs the metric's table and gets it pinned is a table the recall can no longer lose. Also checks
 * that ambiguous metrics carry their alternatives. Writes results/semantic/pinning_check.json.
 */
class MetricTablePinningOfflineTest {

	static final ObjectMapper M = new ObjectMapper();

	@Test
	void pinnedTablesAgainstGold() throws Exception {
		Path root = Path.of("..").toAbsolutePath().normalize();
		Path questions = root.resolve("eval/nl2sql/questions.jsonl");
		Path examples = root.resolve("eval/baozun/examples.jsonl");
		if (!Files.exists(questions)) {
			return;
		}
		int withMetric = 0, pinnedTotal = 0, pinnedInGold = 0, allPinnedInGold = 0;
		List<Map<String, Object>> misses = new ArrayList<>();
		for (Path p : List.of(questions, examples)) {
			if (!Files.exists(p)) {
				continue;
			}
			for (String line : Files.readAllLines(p)) {
				if (line.isBlank()) {
					continue;
				}
				JsonNode n = M.readTree(line);
				String q = n.path("question").asText();
				var resolved = MetricRuleOfflineEvalTest.resolveAs(q, n.path("user").asText(""));
				if (resolved.isEmpty() || n.path("gold_sql").asText().isBlank()) {
					continue; // multi-step tasks have no single gold SQL
				}
				withMetric++;
				Set<String> gold = tables(n.path("gold_sql").asText());
				List<String> pinned = resolved.stream().flatMap(r -> r.tables().stream()).distinct().toList();
				pinnedTotal += pinned.size();
				long in = pinned.stream().filter(gold::contains).count();
				pinnedInGold += (int) in;
				if (in == pinned.size()) {
					allPinnedInGold++;
				}
				else {
					misses.add(Map.of("id", n.path("id").asText(), "question", q, "metrics",
							resolved.stream().map(r -> r.metric() + "/" + r.variant()).toList(), "pinned", pinned,
							"gold_tables", gold));
				}
			}
		}
		Map<String, Object> report = new LinkedHashMap<>();
		report.put("questions_with_contracted_metric", withMetric);
		report.put("pinned_tables", pinnedTotal);
		report.put("pinned_tables_used_by_gold", pinnedInGold);
		report.put("questions_all_pinned_in_gold", allPinnedInGold);
		report.put("not_in_gold", misses);
		Path out = root.resolve("results/semantic/pinning_check.json");
		Files.createDirectories(out.getParent());
		M.writerWithDefaultPrettyPrinter().writeValue(out.toFile(), report);
		System.out.println("pinning questions=" + withMetric + " pinned=" + pinnedTotal + " in_gold=" + pinnedInGold
				+ " all_in_gold=" + allPinnedInGold);
		assertThat(withMetric).isGreaterThan(0);
	}

	@Test
	void ambiguousMetricListsTheDefinitionsNotUsed() {
		var general = MetricRuleOfflineEvalTest.resolveAs("2026年3月各店铺的销售额是多少？", "");
		assertThat(general).hasSize(1);
		assertThat(general.get(0).variant()).isNull();
		assertThat(general.get(0).alternativesText()).contains("青岚合同口径").contains("财务确认口径");
		assertThat(general.get(0).tables()).containsExactly("trd_order");
		var finance = MetricRuleOfflineEvalTest.resolveAs("2026年3月各店铺的销售额是多少？", "finance");
		assertThat(finance.get(0).variant()).isEqualTo("财务确认口径");
		assertThat(finance.get(0).alternativesText()).contains("通用口径");
		assertThat(finance.get(0).tables()).contains("trd_daily_shop_sales");
		// a metric with a single definition has nothing to add
		assertThat(MetricRuleOfflineEvalTest.resolveAs("2026年3月GMV", "").get(0).alternativesText()).isEmpty();
		// alternatives survive the trip through the graph state
		var back = new SemanticLayer(new com.alibaba.cloud.ai.dataagent.service.nl2sql.GbiNl2sqlProperties())
			.fromState(SemanticLayer.toState(general));
		assertThat(back.get(0).alternativesText()).isEqualTo(general.get(0).alternativesText());
		assertThat(SemanticLayer.pinnedTables(SemanticLayer.toState(general))).containsExactly("trd_order");
	}

	static Set<String> tables(String sql) {
		try {
			return new TablesNamesFinder<Void>().getTables(CCJSqlParserUtil.parse(sql))
				.stream()
				.map(t -> t.replace("`", "").toLowerCase(Locale.ROOT))
				.map(t -> t.substring(t.lastIndexOf('.') + 1))
				.collect(Collectors.toSet());
		}
		catch (Exception e) {
			return Set.of();
		}
	}

}
