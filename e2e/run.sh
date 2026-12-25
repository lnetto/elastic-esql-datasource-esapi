#!/usr/bin/env bash
# End-to-end test: the plugin in a real Elasticsearch, for every supported version.
#   e2e/run.sh                 every release from minEsVersion on, with the published zips
#   e2e/run.sh --local 9.6.0   one version, built from this checkout
# Creates the data source and every dataset exactly as the README says, queries each, and checks
# that APIs run as the querying user. Needs Docker, jq and gh.
ZIP_PREFIX=esql-datasource-esapi
source "$(dirname "$0")/lib.sh"

backends_up() { :; }   # the plugin only calls the node it runs on

test_version() {
  es_up || return 1
  check "plugin installed" "$ZIP_PREFIX" "$(es GET '/_cat/plugins?h=component' | sort -u | grep -x "$ZIP_PREFIX" || true)"

  check "create data source" "true" "$(es PUT /_query/data_source/esapi '{"type":"es_api","description":"Elastic API Endpoint"}' | jq -r '.acknowledged // .')"

  # every dataset from the README's paste-into-Dev-Tools block
  local name body n=0 bad=""
  while IFS=$'\t' read -r name body; do
    n=$((n + 1))
    [ "$(es PUT "/_query/dataset/$name" "$body" | jq -r '.acknowledged // .')" = true ] || bad+=" $name"
  done < <(awk '/^## 3\./,/^### Empty datasets/' "$REPO_DIR/README.md" \
           | awk '/^PUT _query\/dataset\//{sub("PUT _query/dataset/",""); name=$0; next} name{print name "\t" $0; name=""}')
  check "README datasets created ($n)" "" "${bad# }"
  check "README lists the datasets" ">=40" "$n"

  # give every API something to return on a fresh node
  es PUT /e2e-sample '{"aliases":{"e2e-alias":{}}}' >/dev/null
  es POST '/e2e-sample/_doc?refresh=true' '{"msg":"hello"}' >/dev/null
  es POST /logs-e2e-default/_doc "{\"@timestamp\":\"$(date -u +%FT%TZ)\",\"message\":\"hello\"}" >/dev/null
  es PUT /_cluster/settings '{"persistent":{"indices.recovery.max_bytes_per_sec":"50mb"}}' >/dev/null
  es PUT /_snapshot/e2e_repo '{"type":"fs","settings":{"location":"/tmp/snapshots"}}' >/dev/null
  es PUT /_slm/policy/e2e-nightly '{"schedule":"0 30 1 * * ?","name":"<e2e-{now/d}>","repository":"e2e_repo"}' >/dev/null
  es POST /_security/api_key '{"name":"e2e"}' >/dev/null

  # each dataset answers; the ones the README marks "can be empty" may have no rows
  local empty_ok
  empty_ok=$(awk '/^## 3\./,/^### Empty/' "$REPO_DIR/README.md" | grep '⚪' | grep -o '`esapi_[a-z_]*`' | tr -d '`' | sort -u)
  while IFS=$'\t' read -r name _; do
    local r; r=$(esql "FROM $name | STATS n = COUNT(*)")
    if [ "$name" = esapi_kibana_tasks ]; then
      # no Kibana here, so no task index: the query must fail with the API's answer, not crash
      check "FROM $name without Kibana: clean error" "~index_not_found_exception" "$(err <<<"$r")"
    elif grep -qx "$name" <<<"$empty_ok"; then
      check "FROM $name" "~^[0-9]+$" "$(col n <<<"$r")$(err <<<"$r")"
    else
      check "FROM $name has rows" ">=1" "$(col n <<<"$r")$(err <<<"$r")"
    fi
  done < <(awk '/^## 3\./,/^### Empty datasets/' "$REPO_DIR/README.md" \
           | awk '/^PUT _query\/dataset\//{sub("PUT _query/dataset/",""); print $0 "\t"}')

  # values, not just row counts
  local r
  r=$(esql 'FROM esapi_cluster_health | KEEP status, number_of_nodes')
  check "cluster_health status" "~^(green|yellow)$" "$(col status <<<"$r")$(err <<<"$r")"
  check "cluster_health number_of_nodes" "1" "$(col number_of_nodes <<<"$r")"
  r=$(esql 'FROM esapi_license | KEEP type, status')
  check "license type" "trial" "$(col type <<<"$r")$(err <<<"$r")"
  check "license status" "active" "$(col status <<<"$r")"
  r=$(esql 'FROM esapi_cat_plugins | KEEP component')
  check "cat_plugins lists this plugin" "$ZIP_PREFIX" "$(col component <<<"$r" | grep -x "$ZIP_PREFIX" | head -1)$(err <<<"$r")"
  r=$(esql 'FROM esapi_cat_indices | WHERE index == "e2e-sample" | EVAL docs = TO_LONG(docs.count) | KEEP docs')
  check "cat_indices sees e2e-sample with 1 doc" "1" "$(col docs <<<"$r")$(err <<<"$r")"
  r=$(esql 'FROM esapi_cat_aliases | WHERE alias == "e2e-alias" | KEEP index')
  check "cat_aliases sees e2e-alias" "e2e-sample" "$(col index <<<"$r")$(err <<<"$r")"
  r=$(esql 'FROM esapi_transforms | STATS n = COUNT(*)')
  check "empty dataset counts 0" "0" "$(col n <<<"$r")$(err <<<"$r")"

  # APIs whose answer changes size on every call: planning and execution must read the same response
  local ds i bad
  for ds in esapi_index_stats esapi_nodes_stats esapi_tasks; do
    bad=""
    for i in $(seq 1 10); do
      r=$(esql "FROM $ds | STATS n = COUNT(*)")
      [[ "$(col n <<<"$r")" =~ ^[1-9][0-9]*$ ]] || { bad="run $i: $(err <<<"$r")"; break; }
    done
    check "FROM $ds 10 times in a row" "" "$bad"
  done

  # a _search response is ref-counted and released once it has been read: the hits must have been read before that
  es PUT /_query/dataset/esapi_e2e_search '{"data_source":"esapi","resource":"esapi://e2e-sample/_search","description":"e2e-sample hits","settings":{"body":{"size":10}}}' >/dev/null
  r=$(esql 'FROM esapi_e2e_search | KEEP msg')
  check "FROM a _search dataset reads its hits" "hello" "$(col msg <<<"$r")$(err <<<"$r")"

  # limits (README "Your own")
  check "timeout over 300 s refused" "~must be at most 300 seconds" \
    "$(es PUT /_query/dataset/esapi_e2e_slow '{"data_source":"esapi","resource":"esapi://_cluster/health","description":"too patient","settings":{"timeout":3600}}')"

  # runs as the querying user (README "4. Access"); with security on, a call that carried no user would be refused
  r=$(esql 'FROM esapi_security_authenticate | KEEP username')
  check "authenticate as elastic" "elastic" "$(col username <<<"$r")$(err <<<"$r")"
  es PUT /_security/role/e2e_esapi_reader '{"indices":[{"names":["esapi_*"],"privileges":["read"]}]}' >/dev/null
  es PUT /_security/user/e2e_reader '{"password":"e2e-reader-pw","roles":["e2e_esapi_reader"]}' >/dev/null
  r=$(esql 'FROM esapi_security_authenticate | KEEP username' e2e_reader:e2e-reader-pw)
  check "authenticate as e2e_reader" "e2e_reader" "$(col username <<<"$r")$(err <<<"$r")"
  r=$(esql 'FROM esapi_nodes_stats | STATS n = COUNT(*)' e2e_reader:e2e-reader-pw)
  check "no monitor privilege: nodes_stats refused" "~security_exception" "$(err <<<"$r")"
  r=$(esql 'FROM esapi_cluster_health | STATS n = COUNT(*)' e2e_reader:e2e-reader-pw)
  check "no monitor privilege: cluster_health refused" "~security_exception" "$(err <<<"$r")"

  # the plugin ships no entitlement policy: nothing above may have been refused to it for want of one
  check "no entitlement refused to the plugin" "0" "$(compose logs es 2>&1 | grep -i 'not.entitled' | grep -c "$ZIP_PREFIX" || true)"
}

main
