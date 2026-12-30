package com.alibaba.cloud.ai.dataagent.service.semantic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Which of the dataset-v3 trap SQLs (eval/nl2sql/questions_v3.jsonl) do the existing metric and grain checks stop, with
 * no model calls? Checked twice: against this turn's question only (what SqlExecuteNode does today) and against the
 * question joined with the earlier turns. Writes results/v3/offline_check.json.
 */
class V3TrapOfflineTest {

	static final ObjectMapper M = new ObjectMapper();

	@Test
	void trapsAgainstExistingChecks() throws Exception {
		Path root = GrainOfflineEvalTest.root();
		Path file = root.resolve("eval/nl2sql/questions_v3.jsonl");
		if (!Files.exists(file)) {
			return;
		}
		GrainChecker grain = GrainOfflineEvalTest.checker();
		int wrong = 0, caught = 0, caughtWithContext = 0, gold = 0, goldFlagged = 0;
		Map<String, int[]> byTrap = new TreeMap<>();
		List<Map<String, Object>> cases = new ArrayList<>();
		for (String line : Files.readAllLines(file)) {
			JsonNode n = M.readTree(line);
			String now = n.path("question").asText();
			StringBuilder all = new StringBuilder();
			n.path("context").forEach(c -> all.append(c.asText()).append('\n'));
			all.append(now);
			if (n.hasNonNull("gold_sql")) {
				gold++;
				var v = violations(grain, n.path("gold_sql").asText(), all.toString());
				if (!v.isEmpty()) {
					goldFlagged++;
					cases.add(Map.of("id", n.path("id").asText() + "/gold", "violations", v));
				}
			}
			if (n.hasNonNull("wrong_sql")) {
				wrong++;
				var a = violations(grain, n.path("wrong_sql").asText(), now);
				var b = violations(grain, n.path("wrong_sql").asText(), all.toString());
				int[] t = byTrap.computeIfAbsent(n.path("family").asText() + " " + n.path("trap").asText(), k -> new int[3]);
				t[0]++;
				if (!a.isEmpty()) {
					caught++;
					t[1]++;
				}
				if (!b.isEmpty()) {
					caughtWithContext++;
					t[2]++;
				}
				cases.add(Map.of("id", n.path("id").asText() + "/wrong", "this_turn", a, "with_context", b));
			}
		}
		Map<String, Object> report = new LinkedHashMap<>();
		report.put("wrong_sql", wrong);
		report.put("caught_this_turn", caught);
		report.put("caught_with_context", caughtWithContext);
		report.put("gold_sql", gold);
		report.put("gold_flagged", goldFlagged);
		report.put("by_trap_total_thisTurn_withContext", byTrap);
		report.put("cases", cases);
		Path out = root.resolve("results/v3/offline_check.json");
		Files.createDirectories(out.getParent());
		M.writerWithDefaultPrettyPrinter().writeValue(out.toFile(), report);
		System.out.println("v3_traps wrong=" + wrong + " caught=" + caught + " with_context=" + caughtWithContext + " gold=" + gold
				+ " gold_flagged=" + goldFlagged);
		assertThat(wrong).isGreaterThan(0);
	}

	private static List<String> violations(GrainChecker grain, String sql, String question) {
		List<String> out = new ArrayList<>();
		MetricRuleChecker.check(sql, question, MetricRuleOfflineEvalTest.R.resolve(question, Set.of(), null))
			.forEach(v -> out.add("METRIC " + v.describe()));
		grain.check(sql, question).forEach(v -> out.add("GRAIN " + v.describe()));
		return out;
	}

}
