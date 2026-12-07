package com.alibaba.cloud.ai.dataagent.service.semantic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Offline numbers for the grain checks, no model calls:
 * <ul>
 * <li>false positives on every gold SQL (320 问数 + 宝尊 examples);</li>
 * <li>the crafted wrong / right pairs in eval/grain/cases.jsonl (wrong must be caught, right must pass);</li>
 * <li>every SQL the agent actually executed in recorded runs (step7 sample40 both configs, 宝尊 replays, report
 * runs), with the run's EX verdict where the runner recorded one.</li>
 * </ul>
 * Writes results/grain/offline_check.json when run from the repository.
 */
class GrainOfflineEvalTest {

	static final ObjectMapper M = new ObjectMapper();

	static Path root() {
		return Path.of("..").toAbsolutePath().normalize();
	}

	static GrainChecker checker() throws Exception {
		Map<String, Set<String>> catalog = new HashMap<>();
		Path tables = root().resolve("dataset/metadata/tables.json");
		if (Files.exists(tables)) {
			for (JsonNode t : M.readTree(tables.toFile())) {
				Set<String> cols = new HashSet<>();
				t.path("columns").forEach(c -> cols.add(c.path("name").asText().toLowerCase(Locale.ROOT)));
				catalog.put(t.path("name").asText().toLowerCase(Locale.ROOT), cols);
			}
		}
		return new GrainChecker(TableGrains.load("classpath:gbi/table-grains.yml"), catalog);
	}

	@Test
	void offlineNumbers() throws Exception {
		Path root = root();
		Path questions = root.resolve("eval/nl2sql/questions.jsonl");
		Path examples = root.resolve("eval/baozun/examples.jsonl");
		Path cases = root.resolve("eval/grain/cases.jsonl");
		if (!Files.exists(questions)) {
			return;
		}
		GrainChecker g = checker();
		Map<String, Object> report = new LinkedHashMap<>();

		// 1. gold SQL false positives
		List<Map<String, Object>> fps = new ArrayList<>();
		int gold = 0;
		for (Path p : List.of(questions, examples)) {
			if (!Files.exists(p)) {
				continue;
			}
			for (String line : Files.readAllLines(p)) {
				if (line.isBlank()) {
					continue;
				}
				JsonNode n = M.readTree(line);
				String q = questionWithContext(n), sql = n.path("gold_sql").asText();
				gold++;
				var v = g.check(sql, q);
				if (!v.isEmpty()) {
					fps.add(Map.of("id", n.path("id").asText(), "question", q, "sql", sql, "violations",
							v.stream().map(GrainChecker.Violation::describe).toList()));
				}
			}
		}
		// timing: every gold SQL checked again, wall time per check
		List<String> all = new ArrayList<>();
		for (Path p : List.of(questions, examples)) {
			if (Files.exists(p)) {
				for (String line : Files.readAllLines(p)) {
					if (!line.isBlank()) {
						all.add(M.readTree(line).path("gold_sql").asText());
					}
				}
			}
		}
		all.forEach(s -> g.check(s, "每月")); // warm up
		long t0 = System.nanoTime();
		for (int k = 0; k < 5; k++) {
			all.forEach(s -> g.check(s, "每月"));
		}
		double msPerSql = (System.nanoTime() - t0) / 1e6 / (5.0 * all.size());
		report.put("ms_per_check", Math.round(msPerSql * 1000) / 1000.0);
		report.put("gold_sql", gold);
		report.put("gold_false_positives", fps.size());
		report.put("false_positive_cases", fps);

		// 2. crafted pairs
		List<Map<String, Object>> pairs = new ArrayList<>();
		int caught = 0, rightPass = 0, n = 0;
		if (Files.exists(cases)) {
			for (String line : Files.readAllLines(cases)) {
				if (line.isBlank()) {
					continue;
				}
				JsonNode c = M.readTree(line);
				n++;
				var w = g.check(c.path("wrong_sql").asText(), c.path("question").asText());
				var r = g.check(c.path("right_sql").asText(), c.path("question").asText());
				boolean kindOk = w.stream().anyMatch(v -> v.kind().name().equals(c.path("kind").asText()));
				if (kindOk) {
					caught++;
				}
				if (r.isEmpty()) {
					rightPass++;
				}
				pairs.add(Map.of("id", c.path("id").asText(), "wrong_caught", kindOk, "right_passed", r.isEmpty(),
						"wrong_violations", w.stream().map(GrainChecker.Violation::describe).toList(), "right_violations",
						r.stream().map(GrainChecker.Violation::describe).toList()));
			}
		}
		report.put("cases", n);
		report.put("cases_wrong_caught", caught);
		report.put("cases_right_passed", rightPass);
		report.put("case_results", pairs);

		// 3. recorded executed SQL
		List<Map<String, Object>> recorded = new ArrayList<>();
		for (String cfg : List.of("v2", "upstream_recall")) {
			Path f = root.resolve("eval/nl2sql/results/sample40/" + cfg + "/results.jsonl");
			if (!Files.exists(f)) {
				continue;
			}
			for (String line : Files.readAllLines(f)) {
				JsonNode r = M.readTree(line);
				String q = questionWithContext(r);
				int i = 0;
				for (JsonNode s : r.path("sql_executed")) {
					var v = g.check(s.asText(), q);
					Map<String, Object> m = new LinkedHashMap<>();
					m.put("run", "sample40/" + cfg + "/" + r.path("id").asText());
					m.put("sql_index", i++);
					m.put("final", s.asText().equals(r.path("final_sql").asText()));
					m.put("ex", r.path("ex").isBoolean() ? r.path("ex").asBoolean() : null);
					m.put("flagged", !v.isEmpty());
					m.put("violations", v.stream().map(GrainChecker.Violation::describe).toList());
					m.put("sql", s.asText());
					recorded.add(m);
				}
			}
		}
		Path baozun = root.resolve("results/baozun");
		if (Files.isDirectory(baozun)) {
			try (var files = Files.list(baozun)) {
				for (Path f : files.filter(x -> x.toString().endsWith(".json")).sorted().toList()) {
					JsonNode r = M.readTree(f.toFile());
					String q = r.path("question").asText();
					int i = 0;
					for (JsonNode s : r.path("sql_executed")) {
						var v = g.check(s.asText(), q);
						Map<String, Object> m = new LinkedHashMap<>();
						m.put("run", "baozun/" + f.getFileName());
						m.put("sql_index", i++);
						m.put("flagged", !v.isEmpty());
						m.put("violations", v.stream().map(GrainChecker.Violation::describe).toList());
						m.put("sql", s.asText());
						recorded.add(m);
					}
				}
			}
		}
		// holdout runs of 2026-11-29 (PR #13 vs PR #14 backends, scored by the other thread on regenerated gold;
		// S04-1/2/3 have an empty gold answer and are left out). The checker was not tuned on these runs.
		List<Map<String, Object>> holdout = new ArrayList<>();
		for (String cfg : List.of("pr13", "pr14")) {
			Path f = root.resolve("eval/grain/holdout-2026-11-29/" + cfg + "/results.jsonl");
			if (!Files.exists(f)) {
				continue;
			}
			for (String line : Files.readAllLines(f)) {
				JsonNode r = M.readTree(line);
				if (r.path("id").asText().startsWith("S04-") || r.path("final_sql").asText("").isBlank()) {
					continue;
				}
				var v = g.check(r.path("final_sql").asText(), questionWithContext(r));
				Map<String, Object> m = new LinkedHashMap<>();
				m.put("run", cfg + "/" + r.path("id").asText());
				m.put("ex", r.path("ex").isBoolean() ? r.path("ex").asBoolean() : null);
				m.put("flagged", !v.isEmpty());
				m.put("violations", v.stream().map(GrainChecker.Violation::describe).toList());
				m.put("sql", r.path("final_sql").asText());
				holdout.add(m);
			}
		}
		report.put("holdout_final_sql", holdout.size());
		report.put("holdout_wrong", holdout.stream().filter(h -> Boolean.FALSE.equals(h.get("ex"))).count());
		report.put("holdout_wrong_flagged",
				holdout.stream().filter(h -> Boolean.FALSE.equals(h.get("ex")) && (Boolean) h.get("flagged")).count());
		report.put("holdout_right", holdout.stream().filter(h -> Boolean.TRUE.equals(h.get("ex"))).count());
		report.put("holdout_right_flagged",
				holdout.stream().filter(h -> Boolean.TRUE.equals(h.get("ex")) && (Boolean) h.get("flagged")).count());
		report.put("holdout_flagged_cases", holdout.stream().filter(h -> (Boolean) h.get("flagged")).toList());
		report.put("recorded_executed_sql", recorded.size());
		report.put("recorded_flagged", recorded.stream().filter(r -> (Boolean) r.get("flagged")).count());
		report.put("recorded_flagged_cases", recorded.stream().filter(r -> (Boolean) r.get("flagged")).toList());

		Path out = root.resolve("results/grain/offline_check.json");
		Files.createDirectories(out.getParent());
		M.writerWithDefaultPrettyPrinter().writeValue(out.toFile(), report);
		System.out.println("grain_offline ms_per_check=" + report.get("ms_per_check") + " gold=" + gold + " fp=" + fps.size() + " cases=" + n + " wrong_caught=" + caught
				+ " right_passed=" + rightPass + " holdout_wrong_flagged=" + report.get("holdout_wrong_flagged") + "/"
				+ report.get("holdout_wrong") + " holdout_right_flagged=" + report.get("holdout_right_flagged") + "/"
				+ report.get("holdout_right") + " recorded_flagged=" + report.get("recorded_flagged") + "/"
				+ recorded.size());
		assertThat(gold).isGreaterThan(0);
	}

	/** The current turn only: SqlExecuteNode checks against the user's input of this turn. */
	static String questionWithContext(JsonNode n) {
		return n.path("question").asText();
	}

}
