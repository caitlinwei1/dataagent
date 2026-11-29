package com.alibaba.cloud.ai.dataagent.service.semantic;

import net.sf.jsqlparser.expression.BinaryExpression;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.ExpressionVisitorAdapter;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.Parenthesis;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.relational.Between;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.expression.operators.relational.ExpressionList;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectItem;
import net.sf.jsqlparser.statement.select.WithItem;
import net.sf.jsqlparser.util.TablesNamesFinder;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Grain checks on one SQL, before it runs: the third kind of "runs fine, answers the wrong number" after wrong table
 * and wrong metric definition.
 *
 * <ol>
 * <li><b>FANOUT</b> (join 错粒度): an aggregate over columns of table A (SUM / AVG / COUNT without DISTINCT) while the
 * same SELECT joins a table B whose join columns do not cover a unique key of B. Every A row is repeated once per
 * matching B row, so the sum is inflated (SUM(order.pay_amount) after joining order items: each order counted once per
 * SKU). Grain = unique keys from {@link TableGrains}; a derived table's grain is its GROUP BY / DISTINCT columns, a
 * single-row aggregate has grain {} and never fans out. Equality to a constant in WHERE also binds a column.</li>
 * <li><b>DETAIL_ROWS</b> (汇总表没汇总): no aggregate, no GROUP BY, reads a periodic table (daily summary / snapshot)
 * over a range of periods, sorts by one of its measures and LIMITs: the top-N are day rows, not entities (step7 J02-1:
 * "4月销量最高的3个SKU" answered with the 3 best SKU-days).</li>
 * <li><b>TIME_GRAIN</b> (输出粒度和问题不一致): the question asks for one row per month (每月 / 环比上月) and the outermost
 * GROUP BY is a day column, or asks per day (每天) and the SQL groups by month or not by time at all (step7 M10-2).</li>
 * </ol>
 *
 * Unknown cases (non-equi join conditions, derived tables whose grain cannot be read off) are treated as safe: the
 * check must not block correct SQL (gold SQL false positives are measured in GrainOfflineEvalTest).
 */
public final class GrainChecker {

	public enum Kind {

		FANOUT, DETAIL_ROWS, TIME_GRAIN

	}

	public record Violation(Kind kind, String message, String hint) {

		public String describe() {
			return "[粒度/" + kind + "] " + message + (hint == null ? "" : "。" + hint);
		}

	}

	private static final Set<String> MULTIPLYING = Set.of("sum", "avg", "count");

	private static final Set<String> ALL_AGGREGATES = Set.of("sum", "avg", "count", "min", "max", "group_concat",
			"string_agg", "listagg", "stddev", "variance");

	private static final Pattern Q_MONTH = Pattern.compile("每个?月|按月|月度|各月|逐月|分月|月环比|环比上个?月|和上个?月比|比上个?月|较上月|月趋势|月走势");

	private static final Pattern Q_DAY = Pattern.compile("每一?天|每日|按天|按日|逐日|日度|分日|日趋势|日走势|每天");

	private final TableGrains grains;

	/** table → its columns; used to resolve unqualified columns. May be empty. */
	private final Map<String, Set<String>> catalog;

	public GrainChecker(TableGrains grains, Map<String, Set<String>> catalog) {
		this.grains = grains;
		this.catalog = catalog == null ? Map.of() : catalog;
	}

	/** Empty when the SQL passes or cannot be parsed. {@code question} may be null (time grain is then skipped). */
	public List<Violation> check(String sql, String question) {
		List<Violation> out = new ArrayList<>();
		if (sql == null || sql.isBlank()) {
			return out;
		}
		Statement st;
		try {
			st = CCJSqlParserUtil.parse(sql);
		}
		catch (Exception e) {
			return out;
		}
		if (!(st instanceof Select select)) {
			return out;
		}
		Map<String, Select> ctes = new HashMap<>();
		if (select.getWithItemsList() != null) {
			for (WithItem<?> w : select.getWithItemsList()) {
				if (w.getAlias() != null) {
					ctes.put(lower(w.getAlias().getName()), w.getSelect());
				}
			}
		}
		Set<String> seen = new LinkedHashSet<>();
		try {
			new TablesNamesFinder<Void>() {
				{
					init(false);
				}

				@Override
				public <S> Void visit(PlainSelect ps, S ctx) {
					for (Violation v : checkSelect(ps, ctes)) {
						if (seen.add(v.describe())) {
							out.add(v);
						}
					}
					return super.visit(ps, ctx);
				}
			}.getTables(st);
		}
		catch (RuntimeException e) {
			return out;
		}
		if (question != null) {
			PlainSelect top = outermost(select);
			if (top != null) {
				Violation v = timeGrain(top, question);
				if (v != null) {
					out.add(v);
				}
			}
		}
		return out;
	}

	// ---------------------------------------------------------------- one SELECT

	/** One FROM / JOIN item of a SELECT. */
	private static final class Item {

		final String alias;

		final String table; // base table name, null for derived

		final List<Set<String>> keys; // null = unknown grain

		final Set<String> columns; // known columns, may be empty

		Item(String alias, String table, List<Set<String>> keys, Set<String> columns) {
			this.alias = alias;
			this.table = table;
			this.keys = keys;
			this.columns = columns;
		}

		String name() {
			return table != null ? table : alias;
		}

	}

	private List<Violation> checkSelect(PlainSelect ps, Map<String, Select> ctes) {
		List<Violation> out = new ArrayList<>();
		Map<String, Item> items = new LinkedHashMap<>();
		List<FromItem> froms = new ArrayList<>();
		if (ps.getFromItem() != null) {
			froms.add(ps.getFromItem());
		}
		List<Expression> conds = new ArrayList<>();
		if (ps.getJoins() != null) {
			for (Join j : ps.getJoins()) {
				froms.add(j.getRightItem());
				if (j.getOnExpressions() != null) {
					j.getOnExpressions().forEach(e -> conjuncts(e, conds));
				}
				if (j.getUsingColumns() != null && !j.getUsingColumns().isEmpty()) {
					return out; // USING joins: rare, columns are unqualified; skip
				}
			}
		}
		for (FromItem f : froms) {
			Item it = item(f, ctes);
			if (it == null) {
				return out; // lateral / table function etc.
			}
			items.put(it.alias, it);
		}
		if (items.isEmpty()) {
			return out;
		}
		conjuncts(ps.getWhere(), conds);
		String mainAlias = items.keySet().iterator().next();

		// aggregates in this SELECT (not inside its subqueries)
		List<Function> aggs = new ArrayList<>();
		List<Expression> aggRoots = new ArrayList<>();
		for (SelectItem<?> si : ps.getSelectItems()) {
			aggRoots.add(si.getExpression());
		}
		aggRoots.add(ps.getHaving());
		if (ps.getOrderByElements() != null) {
			ps.getOrderByElements().forEach(o -> aggRoots.add(o.getExpression()));
		}
		for (Expression e : aggRoots) {
			if (e != null) {
				collectAggregates(e, aggs);
			}
		}

		if (items.size() > 1 && !aggs.isEmpty()) {
			Set<String> reported = new HashSet<>();
			for (Function f : aggs) {
				String fn = lower(f.getName());
				if (!MULTIPLYING.contains(fn) || f.isDistinct()) {
					continue;
				}
				Set<String> sources = new LinkedHashSet<>();
				if (f.isAllColumns() || f.getParameters() == null || f.getParameters().isEmpty()) {
					sources.add(mainAlias);
				}
				else {
					for (Column c : columnsOf(f.getParameters())) {
						String a = owner(c, items);
						if (a != null) {
							sources.add(a);
						}
					}
				}
				if (sources.isEmpty()) {
					// COUNT(*) / COUNT(1) counts the joined rows. Its intended grain is that of the other aggregates
					// of the same SELECT when there are any (a ratio like SUM(on_time) / COUNT(*) over shipments),
					// else the FROM table.
					if (!fn.equals("count")) {
						continue;
					}
					for (Function other : aggs) {
						if (other != f && other.getParameters() != null && MULTIPLYING.contains(lower(other.getName()))) {
							for (Column c : columnsOf(other.getParameters())) {
								String a = owner(c, items);
								if (a != null) {
									sources.add(a);
								}
							}
						}
					}
					if (sources.isEmpty()) {
						sources.add(mainAlias);
					}
				}
				String culprit = fanout(sources, items, conds);
				if (culprit != null && reported.add(sources + "->" + culprit)) {
					Item c = items.get(culprit);
					String src = String.join("、", sources.stream().map(a -> items.get(a).name()).toList());
					out.add(new Violation(Kind.FANOUT,
							f + " 按 " + src + " 的粒度计算（" + grains.label(items.get(sources.iterator().next()).name())
									+ "），但同一层 JOIN 了 " + c.name() + "（" + labelOf(c)
									+ "），关联条件没有落在它的唯一键上，" + src + " 的每一行会按匹配行数重复，结果被放大",
							"先把 " + c.name() + " 在子查询里按关联键聚合或去重后再 JOIN，或改用 EXISTS / IN 过滤；"
									+ "要按明细维度拆分金额时改用明细表自己的金额字段（如 trd_order_item.pay_share）；计数用 COUNT(DISTINCT 主键)"));
				}
			}
		}

		if (aggs.isEmpty() && ps.getGroupBy() == null && ps.getLimit() != null && ps.getOrderByElements() != null) {
			Violation v = detailRows(ps, items, conds);
			if (v != null) {
				out.add(v);
			}
		}
		return out;
	}

	private String labelOf(Item it) {
		if (it.table != null) {
			return grains.label(it.table);
		}
		return it.keys == null ? "粒度未知的子查询" : "子查询，一行一个 " + it.keys;
	}

	/**
	 * BFS from the aggregate's tables over equality edges. Entering table Y is safe when the Y columns equated to
	 * visited tables (or to constants) cover one of Y's unique keys. Returns the alias of the first table that is not.
	 */
	private String fanout(Set<String> sources, Map<String, Item> items, List<Expression> conds) {
		Map<String, Set<String>> constBound = new HashMap<>();
		List<String[]> edges = new ArrayList<>(); // aliasX, colX, aliasY, colY
		Map<String, Set<String>> nonEqui = new HashMap<>();
		for (Expression e : conds) {
			if (e instanceof EqualsTo eq) {
				Column l = eq.getLeftExpression() instanceof Column c ? c : null;
				Column r = eq.getRightExpression() instanceof Column c ? c : null;
				String la = l == null ? null : owner(l, items), ra = r == null ? null : owner(r, items);
				if (la != null && ra != null && !la.equals(ra)) {
					edges.add(new String[] { la, col(l), ra, col(r) });
					continue;
				}
				if (la != null && r == null && columnsOf(eq.getRightExpression()).isEmpty()) {
					constBound.computeIfAbsent(la, k -> new HashSet<>()).add(col(l));
					continue;
				}
				if (ra != null && l == null && columnsOf(eq.getLeftExpression()).isEmpty()) {
					constBound.computeIfAbsent(ra, k -> new HashSet<>()).add(col(r));
					continue;
				}
			}
			// any other condition that ties two tables together (range, function of columns): grain unknown
			Set<String> owners = new HashSet<>();
			for (Column c : columnsOf(e)) {
				String a = owner(c, items);
				if (a != null) {
					owners.add(a);
				}
			}
			if (owners.size() > 1) {
				for (String a : owners) {
					nonEqui.computeIfAbsent(a, k -> new HashSet<>()).addAll(owners);
				}
			}
		}
		Set<String> visited = new LinkedHashSet<>(sources);
		Deque<String> frontier = new ArrayDeque<>(sources);
		boolean progress = true;
		while (progress) {
			progress = false;
			for (String y : items.keySet()) {
				if (visited.contains(y)) {
					continue;
				}
				Set<String> bound = new HashSet<>(constBound.getOrDefault(y, Set.of()));
				boolean linked = false;
				for (String[] ed : edges) {
					if (ed[2].equals(y) && visited.contains(ed[0])) {
						bound.add(ed[3]);
						linked = true;
					}
					else if (ed[0].equals(y) && visited.contains(ed[2])) {
						bound.add(ed[1]);
						linked = true;
					}
				}
				boolean nonEquiLinked = nonEqui.getOrDefault(y, Set.of()).stream().anyMatch(visited::contains);
				if (!linked && !nonEquiLinked) {
					continue; // reached later through another table
				}
				Item it = items.get(y);
				visited.add(y);
				frontier.add(y);
				progress = true;
				if (it.keys == null || nonEquiLinked) {
					continue; // unknown: do not report
				}
				boolean unique = it.keys.stream().anyMatch(bound::containsAll);
				if (!unique) {
					return y;
				}
			}
		}
		// tables never linked by any condition: a cross join multiplies unless that side is a single row
		for (String y : items.keySet()) {
			if (!visited.contains(y)) {
				Item it = items.get(y);
				if (it.keys != null && it.keys.stream().noneMatch(k -> constBound.getOrDefault(y, Set.of()).containsAll(k))) {
					return y;
				}
			}
		}
		return null;
	}

	/** DETAIL_ROWS: top-N over a periodic table's rows across a range of periods, without aggregating. */
	private Violation detailRows(PlainSelect ps, Map<String, Item> items, List<Expression> conds) {
		for (Item it : items.values()) {
			if (it.table == null) {
				continue;
			}
			TableGrains.Grain g = grains.grain(it.table);
			if (g == null || g.timeColumn() == null) {
				continue;
			}
			boolean pinned = false, ranged = false;
			for (Expression e : conds) {
				for (Column c : columnsOf(e)) {
					if (it.alias.equals(owner(c, items)) && g.timeColumn().equals(col(c))) {
						if (e instanceof EqualsTo) {
							pinned = true;
						}
						else {
							ranged = true;
						}
					}
				}
			}
			if (pinned || !ranged) {
				continue;
			}
			for (OrderByElement o : ps.getOrderByElements()) {
				for (Column c : columnsOf(o.getExpression())) {
					String a = owner(c, items);
					if (it.alias.equals(a) && it.keys.stream().noneMatch(k -> k.contains(col(c)))) {
						return new Violation(Kind.DETAIL_ROWS,
								"按 " + it.table + "." + col(c) + " 排序取前几行，但 " + it.table + " 是" + grains.label(it.table)
										+ "，时间范围跨多个周期又没有 GROUP BY，排出来的是单日/单期的行，不是问题要的对象",
								"先按问题要的对象 GROUP BY 并 SUM 这个度量，再 ORDER BY 聚合值 LIMIT");
					}
				}
			}
		}
		return null;
	}

	/** TIME_GRAIN on the outermost SELECT. */
	private Violation timeGrain(PlainSelect top, String question) {
		boolean wantMonth = Q_MONTH.matcher(question).find();
		boolean wantDay = Q_DAY.matcher(question).find();
		if (wantMonth == wantDay) {
			return null; // neither, or both (每月每天…): do not guess
		}
		boolean hasAgg = false;
		for (SelectItem<?> si : top.getSelectItems()) {
			List<Function> a = new ArrayList<>();
			collectAggregates(si.getExpression(), a);
			hasAgg |= !a.isEmpty();
		}
		if (!hasAgg) {
			return null;
		}
		Set<String> found = new HashSet<>();
		if (top.getGroupBy() != null && top.getGroupBy().getGroupByExpressionList() != null) {
			for (Object o : top.getGroupBy().getGroupByExpressionList()) {
				Expression e = (Expression) o;
				// GROUP BY alias → the select item's expression
				if (e instanceof Column c && c.getTable() == null) {
					for (SelectItem<?> si : top.getSelectItems()) {
						if (si.getAlias() != null && lower(si.getAlias().getName()).equals(col(c))) {
							e = si.getExpression();
						}
					}
				}
				String g = timeGrainOf(e);
				if (g != null) {
					found.add(g);
				}
			}
		}
		if (wantMonth && found.contains("day") && !found.contains("month")) {
			return new Violation(Kind.TIME_GRAIN, "问题按月比较/统计，SQL 却按日分组，结果是逐日的行，不是每月一个数",
					"按月分组：DATE_FORMAT(日期, '%Y-%m') 或 month_key，每个月一行");
		}
		if (wantDay && !found.contains("day") && (found.contains("month") || found.isEmpty())) {
			return new Violation(Kind.TIME_GRAIN,
					found.isEmpty() ? "问题要每天的数，SQL 没有按日期分组，只会得到整个区间的一个合计" : "问题要每天的数，SQL 却按月分组",
					"按日期分组：GROUP BY 日期列（或 DATE(时间列)），每天一行");
		}
		return null;
	}

	private static final Pattern DAY_COL = Pattern.compile("(^|_)(date|day)$|^date_key$|^stat_date$|^dt$");

	private static final Pattern MONTH_COL = Pattern.compile("(^|_)month(_key)?$|^year_month$|^ym$|^month_key$");

	private static final Pattern TS_COL = Pattern.compile("_at$|_time$");

	static String timeGrainOf(Expression e) {
		String s = lower(e.toString()).replace("`", "").replace("\"", "");
		if (e instanceof Column c) {
			String n = col(c);
			if (MONTH_COL.matcher(n).find()) {
				return "month";
			}
			if (DAY_COL.matcher(n).find()) {
				return "day";
			}
			if (TS_COL.matcher(n).find()) {
				return "day"; // finer than a day, still not a month
			}
			return null;
		}
		if (e instanceof Function f) {
			String fn = lower(f.getName());
			if (fn.equals("date") || fn.equals("to_date")) {
				return "day";
			}
			if (fn.equals("month") || fn.equals("yearweek") || fn.equals("week")) {
				return fn.equals("month") ? "month" : "week";
			}
			if (fn.equals("date_format") || fn.equals("to_char") || fn.equals("strftime")) {
				boolean d = s.contains("%d") || s.contains("'dd") || s.contains("-dd");
				boolean m = s.contains("%m") || s.contains("mm");
				return d ? "day" : m ? "month" : null;
			}
			if (fn.equals("date_trunc")) {
				return s.contains("'month'") ? "month" : s.contains("'day'") ? "day" : s.contains("'week'") ? "week" : null;
			}
			if ((fn.equals("left") || fn.equals("substr") || fn.equals("substring")) && s.matches(".*,\\s*7\\)$")) {
				return "month";
			}
		}
		return null;
	}

	// ---------------------------------------------------------------- helpers

	private Item item(FromItem f, Map<String, Select> ctes) {
		String alias = f.getAlias() == null ? null : lower(f.getAlias().getName());
		if (f instanceof Table t) {
			String name = lower(t.getName());
			name = name.substring(name.lastIndexOf('.') + 1);
			Select cte = ctes.get(name);
			if (cte != null) {
				return derived(alias == null ? name : alias, cte);
			}
			return new Item(alias == null ? name : alias, name, grains.keys(name), catalog.getOrDefault(name, Set.of()));
		}
		if (f instanceof ParenthesedSelect p) {
			return derived(alias == null ? "_sub" + System.identityHashCode(p) : alias, p.getSelect());
		}
		return null;
	}

	/** Grain of a derived table: GROUP BY outputs, DISTINCT outputs, {} for a single aggregate row, else unknown. */
	private Item derived(String alias, Select s) {
		Select body = s;
		while (body instanceof ParenthesedSelect p) {
			body = p.getSelect();
		}
		if (!(body instanceof PlainSelect ps)) {
			return new Item(alias, null, null, Set.of());
		}
		Map<String, String> outByExpr = new LinkedHashMap<>();
		Set<String> outputs = new LinkedHashSet<>();
		for (SelectItem<?> si : ps.getSelectItems()) {
			String name = si.getAlias() != null ? lower(si.getAlias().getName())
					: si.getExpression() instanceof Column c ? col(c) : lower(si.getExpression().toString());
			outputs.add(name);
			outByExpr.put(norm(si.getExpression().toString()), name);
		}
		List<Set<String>> keys = null;
		if (ps.getGroupBy() != null && ps.getGroupBy().getGroupByExpressionList() != null) {
			Set<String> k = new HashSet<>();
			boolean all = true;
			for (Object o : ps.getGroupBy().getGroupByExpressionList()) {
				Expression e = (Expression) o;
				String out = outByExpr.get(norm(e.toString()));
				if (out == null && e instanceof Column c) {
					out = outputs.contains(col(c)) ? col(c) : null;
				}
				if (out == null) {
					all = false;
				}
				else {
					k.add(out);
				}
			}
			keys = all ? List.of(Set.copyOf(k)) : null;
		}
		else if (ps.getDistinct() != null) {
			keys = List.of(Set.copyOf(outputs));
		}
		else {
			List<Function> aggs = new ArrayList<>();
			ps.getSelectItems().forEach(si -> collectAggregates(si.getExpression(), aggs));
			if (!aggs.isEmpty()) {
				keys = List.of(Set.of());
			}
			else if (ps.getJoins() == null && ps.getFromItem() instanceof Table t) {
				// pass-through of one base table: its keys, if the derived table outputs them
				String name = lower(t.getName());
				name = name.substring(name.lastIndexOf('.') + 1);
				List<Set<String>> base = new ArrayList<>();
				for (Set<String> key : grains.keys(name)) {
					if (outputs.containsAll(key)) {
						base.add(key);
					}
				}
				keys = base.isEmpty() ? null : base;
			}
		}
		return new Item(alias, null, keys, outputs);
	}

	/** Alias of the item a column belongs to; null when unknown or ambiguous. */
	private String owner(Column c, Map<String, Item> items) {
		Table t = c.getTable();
		if (t != null && t.getName() != null) {
			String q = lower(t.getName());
			q = q.substring(q.lastIndexOf('.') + 1);
			if (items.containsKey(q)) {
				return q;
			}
			for (Item it : items.values()) {
				if (q.equals(it.table)) {
					return it.alias;
				}
			}
			return null;
		}
		if (items.size() == 1) {
			return items.keySet().iterator().next();
		}
		String name = col(c);
		String hit = null;
		for (Item it : items.values()) {
			if (it.columns.contains(name)) {
				if (hit != null) {
					return null;
				}
				hit = it.alias;
			}
		}
		return hit;
	}

	private static void conjuncts(Expression e, List<Expression> out) {
		if (e == null) {
			return;
		}
		if (e instanceof Parenthesis p) {
			conjuncts(p.getExpression(), out);
		}
		else if (e instanceof AndExpression a) {
			conjuncts(a.getLeftExpression(), out);
			conjuncts(a.getRightExpression(), out);
		}
		else {
			out.add(e);
		}
	}

	/** Aggregate calls in an expression, not descending into subqueries or into other aggregates. */
	private static void collectAggregates(Expression e, List<Function> out) {
		e.accept(new ExpressionVisitorAdapter<Void>() {
			@Override
			public <S> Void visit(Function f, S ctx) {
				if (f.getName() != null && ALL_AGGREGATES.contains(lower(f.getName()))) {
					out.add(f);
					return null;
				}
				return super.visit(f, ctx);
			}

			@Override
			public <S> Void visit(ParenthesedSelect s, S ctx) {
				return null;
			}

			@Override
			public <S> Void visit(Select s, S ctx) {
				return null;
			}
		}, null);
	}

	/** Columns in an expression, not descending into subqueries. */
	static List<Column> columnsOf(Expression e) {
		List<Column> out = new ArrayList<>();
		if (e == null) {
			return out;
		}
		e.accept(new ExpressionVisitorAdapter<Void>() {
			@Override
			public <S> Void visit(Column c, S ctx) {
				out.add(c);
				return null;
			}

			@Override
			public <S> Void visit(ParenthesedSelect s, S ctx) {
				return null;
			}

			@Override
			public <S> Void visit(Select s, S ctx) {
				return null;
			}
		}, null);
		return out;
	}

	private static List<Column> columnsOf(ExpressionList<?> l) {
		List<Column> out = new ArrayList<>();
		for (Object o : l) {
			out.addAll(columnsOf((Expression) o));
		}
		return out;
	}

	private static PlainSelect outermost(Select s) {
		Select body = s;
		while (body instanceof ParenthesedSelect p) {
			body = p.getSelect();
		}
		return body instanceof PlainSelect ps ? ps : null;
	}

	private static String col(Column c) {
		return lower(c.getColumnName());
	}

	private static String norm(String s) {
		return lower(s).replace("`", "").replace("\"", "").replaceAll("\\s+", "");
	}

	private static String lower(String s) {
		return s == null ? null : s.replace("`", "").replace("\"", "").toLowerCase(Locale.ROOT);
	}

	@SuppressWarnings("unused")
	private static boolean isRange(Expression e) {
		return e instanceof Between || (e instanceof BinaryExpression && !(e instanceof EqualsTo));
	}

}
