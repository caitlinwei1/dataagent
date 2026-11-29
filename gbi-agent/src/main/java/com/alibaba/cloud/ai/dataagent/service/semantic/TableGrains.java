package com.alibaba.cloud.ai.dataagent.service.semantic;

import org.springframework.core.io.DefaultResourceLoader;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * What one row of each table stands for: its unique keys ("grain"). A table not listed is one row per {@code id}.
 * Summary, snapshot and per-month tables declare their composite grain (trd_daily_shop_sales = one row per stat_date ×
 * shop_id). {@link GrainChecker} uses this to tell whether a join can repeat the rows of another table, and whether a
 * query returns rows of a daily table where the question wants one row per entity.
 *
 * <p>
 * {@code time} lists the column of a periodic table that carries its period (stat_date for a daily table); a range
 * filter on it means the query spans several periods.
 */
public final class TableGrains {

	public record Grain(List<Set<String>> keys, String timeColumn, String label) {
	}

	private final Map<String, Grain> tables;

	private TableGrains(Map<String, Grain> tables) {
		this.tables = tables;
	}

	public static TableGrains empty() {
		return new TableGrains(Map.of());
	}

	/** Keys of a table; {@code [id]} unless declared. */
	public List<Set<String>> keys(String table) {
		Grain g = tables.get(table);
		return g == null ? List.of(Set.of("id")) : g.keys();
	}

	public Grain grain(String table) {
		return tables.get(table);
	}

	/** Human label of what one row is, for hints ("一行一单"). */
	public String label(String table) {
		Grain g = tables.get(table);
		if (g != null && g.label() != null) {
			return g.label();
		}
		return "一行一条 " + table + " 记录";
	}

	public static TableGrains load(String location) {
		try (InputStream in = new DefaultResourceLoader().getResource(location).getInputStream()) {
			return parse(new Yaml().load(in));
		}
		catch (Exception e) {
			throw new IllegalStateException("cannot load table grains from " + location + ": " + e.getMessage(), e);
		}
	}

	@SuppressWarnings("unchecked")
	static TableGrains parse(Object root) {
		Map<String, Grain> out = new HashMap<>();
		if (!(root instanceof Map<?, ?> m) || !(m.get("tables") instanceof Map<?, ?> t)) {
			return new TableGrains(out);
		}
		for (Map.Entry<?, ?> e : t.entrySet()) {
			String table = String.valueOf(e.getKey()).toLowerCase(Locale.ROOT);
			Map<String, Object> spec = e.getValue() instanceof Map ? (Map<String, Object>) e.getValue() : Map.of();
			List<Set<String>> keys = new ArrayList<>();
			Object k = spec.get("keys");
			if (k instanceof List<?> l) {
				for (Object key : l) {
					if (key instanceof List<?> cols) {
						keys.add(Set.copyOf(cols.stream().map(c -> String.valueOf(c).toLowerCase(Locale.ROOT)).toList()));
					}
					else {
						keys.add(Set.of(String.valueOf(key).toLowerCase(Locale.ROOT)));
					}
				}
			}
			if (keys.isEmpty()) {
				keys.add(Set.of("id"));
			}
			Object time = spec.get("time");
			Object label = spec.get("label");
			out.put(table, new Grain(List.copyOf(keys), time == null ? null : String.valueOf(time).toLowerCase(Locale.ROOT),
					label == null ? null : String.valueOf(label)));
		}
		return new TableGrains(out);
	}

}
