#!/usr/bin/env bash
# Load dataset v3 next to v2: MySQL database / PG schema gbi_ecommerce_v3. gbi_ecommerce (v2) is never touched.
set -euo pipefail
cd "$(dirname "$0")/.."
MY=${MYSQL_CONTAINER:-data-agent-mysql-datasource}; PG=${PG_CONTAINER:-data-agent-postgres-datasource}
DB=gbi_ecommerce_v3; OUT=${OUT:-$(mktemp -d)}
GBI_DB=$DB python3 dataset/gen_seed.py mysql > "$OUT/base_mysql.sql" & a=$!
GBI_DB=$DB python3 dataset/gen_seed.py pg > "$OUT/base_pg.sql" & b=$!
wait $a; wait $b
python3 dataset/v3/build_v3.py "$OUT"
M="docker exec -i $MY mysql --default-character-set=utf8mb4 -uroot -proot"
P="docker exec -i $PG psql -q -v ON_ERROR_STOP=1 -U postgres -d postgres"
load_mysql() {
  $M < "$OUT/mysql_ddl.sql"; $M $DB < "$OUT/base_mysql.sql"; $M $DB < dataset/derive.sql; $M $DB < "$OUT/mysql_seed.sql"
  sed "s/__DB__/$DB/g" dataset/ddl/readonly_mysql.sql | $M
}
load_pg() {
  $P < "$OUT/pg_ddl.sql"; $P < "$OUT/base_pg.sql"
  (echo "SET search_path TO $DB;"; cat dataset/derive.sql) | $P
  $P < "$OUT/pg_seed.sql"
  sed "s/__DB__/$DB/g" dataset/ddl/readonly_pg.sql | $P
}
(set -e; load_mysql) & a=$!
(set -e; load_pg) & b=$!
wait $a; wait $b
echo "loaded $DB"
