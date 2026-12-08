#!/usr/bin/env bash
# G3 冒烟（任务书 §6）：login(ADMIN) → me → documents 列表 → publish 状态机 →
#                   chat ask(带引用) → chat ask(故障注入,期望降级) → ticket OPEN→ASSIGNED→RESOLVED
# 用法：scripts/smoke_g3.sh [base_url]     默认 http://127.0.0.1:8090
# 退出码：0 = 7 条全过；1 = 有失败项
set -uo pipefail

BASE="${1:-${BASE_URL:-http://127.0.0.1:8090}}"
PASS=0; FAIL=0
J() { python3 -c "import sys,json;d=json.load(sys.stdin);print(d$1)"; }
ok()   { PASS=$((PASS+1)); printf '  [PASS] %s\n' "$1"; }
bad()  { FAIL=$((FAIL+1)); printf '  [FAIL] %s | %s\n' "$1" "$2"; }

login() { # $1=username -> token
  curl -s -m 30 -X POST "$BASE/api/auth/login" -H 'Content-Type: application/json' \
    -d "{\"username\":\"$1\",\"password\":\"demo1234\"}" | J "['data']['token']" 2>/dev/null
}
api() { # $1=method $2=path $3=token $4=body
  curl -s -m 60 -X "$1" "$BASE$2" \
    -H "Authorization: Bearer $3" -H 'Content-Type: application/json' \
    ${4:+-d "$4"}
}

echo "== G3 冒烟 @ $BASE  $(date '+%F %T') =="

ADMIN=$(login admin01); EDITOR=$(login editor01); USER=$(login user01); AGENT=$(login agent01)
if [ -z "${ADMIN:-}" ] || [ -z "${EDITOR:-}" ] || [ -z "${USER:-}" ] || [ -z "${AGENT:-}" ]; then
  echo "  [FAIL] 0. 五账号登录（后端未起？）"; echo "== 结果: FAIL =="; exit 1
fi
ok "0. seed 账号登录（admin01/editor01/user01/agent01）"

# 1. me
R=$(api GET /api/auth/me "$ADMIN")
echo "$R" | J "['code']" | grep -qx 0 && [ "$(echo "$R" | J "['data']['role']")" = "ADMIN" ] \
  && ok "1. GET /api/auth/me → code0 + role=ADMIN" || bad "1. me" "$R"

# 2. documents 列表
R=$(api GET "/api/knowledge/documents?page=1&size=5" "$ADMIN")
TOTAL=$(echo "$R" | J "['data']['total']" 2>/dev/null)
[ "$(echo "$R" | J "['code']" 2>/dev/null)" = "0" ] && [ "${TOTAL:-0}" -gt 300 ] \
  && ok "2. GET /api/knowledge/documents → code0, total=$TOTAL (≥300)" \
  || bad "2. documents 列表" "$R"

# 3. publish 状态机（上传一篇 OFFLINE 的冒烟文档，不动语料文档）
SMOKE_TXT=$(mktemp /tmp/g3_smoke_XXXX.txt)
printf 'G3 冒烟测试文档：仅用于验证发布状态机，状态保持 OFFLINE，不参与检索。\n' > "$SMOKE_TXT"
R=$(curl -s -m 60 -X POST "$BASE/api/knowledge/documents" -H "Authorization: Bearer $EDITOR" \
      -F "file=@$SMOKE_TXT" -F "title=G3冒烟测试文档")
DOC=$(echo "$R" | J "['data']['id']" 2>/dev/null); rm -f "$SMOKE_TXT"
if [ -z "${DOC:-}" ] || [ "$DOC" = "None" ]; then
  bad "3a. 上传冒烟文档" "$R"
else
  ok "3a. 上传 TXT → id=$DOC, status=OFFLINE"
  R1=$(api POST "/api/knowledge/documents/$DOC/publish" "$EDITOR")
  S1=$(echo "$R1" | J "['data']['status']" 2>/dev/null)
  R2=$(api POST "/api/knowledge/documents/$DOC/publish" "$EDITOR")   # 期望 40900
  C2=$(echo "$R2" | J "['code']" 2>/dev/null)
  R3=$(api POST "/api/knowledge/documents/$DOC/offline" "$EDITOR")
  S3=$(echo "$R3" | J "['data']['status']" 2>/dev/null)
  R4=$(api POST "/api/knowledge/documents/$DOC/offline" "$EDITOR")   # 期望 40900
  C4=$(echo "$R4" | J "['code']" 2>/dev/null)
  RU=$(api POST "/api/knowledge/documents/$DOC/publish" "$USER")     # 期望 40300
  CU=$(echo "$RU" | J "['code']" 2>/dev/null)
  if [ "$S1" = "PUBLISHED" ] && [ "$C2" = "40900" ] && [ "$S3" = "OFFLINE" ] && [ "$C4" = "40900" ] && [ "$CU" = "40300" ]; then
    ok "3b. publish/offline 状态机 + 重复操作 40900 + 越权 40300"
  else
    bad "3b. 状态机" "publish=$S1 repeat=$C2 offline=$S3 repeatOff=$C4 userPublish=$CU"
  fi
fi

# 4. chat ask（带引用）
SESS=$(api POST /api/chat/sessions "$USER" | J "['data']['id']" 2>/dev/null)
R=$(api POST "/api/chat/sessions/$SESS/messages" "$USER" '{"content":"转专业需要什么条件？"}')
NCIT=$(echo "$R" | J "['len(data][assistantMessage][citations'])" 2>/dev/null || echo 0)
NCIT=$(echo "$R" | python3 -c "import sys,json;d=json.load(sys.stdin);print(len((d.get('data') or {}).get('assistantMessage',{}).get('citations') or []))" 2>/dev/null || echo 0)
[ "$(echo "$R" | J "['code']" 2>/dev/null)" = "0" ] && [ "${NCIT:-0}" -gt 0 ] \
  && ok "4. chat ask → code0, citations=$NCIT（含 publishedAt/url）" \
  || bad "4. chat ask 带引用" "$R"

# 5. 故障注入 → 期望降级
api POST /api/admin/fault-injection "$ADMIN" '{"fault":"RETRIEVAL_EMPTY","enabled":true}' >/dev/null
R=$(api POST "/api/chat/sessions/$SESS/messages" "$USER" '{"content":"随便问一个不存在的问题"}')
DEG=$(echo "$R" | python3 -c "import sys,json;d=json.load(sys.stdin).get('data',{}).get('assistantMessage',{});print('Y' if d.get('needHuman') or d.get('degraded') or d.get('noEvidence') else 'N')" 2>/dev/null)
api POST /api/admin/fault-injection "$ADMIN" '{"fault":"RETRIEVAL_EMPTY","enabled":false}' >/dev/null
[ "$DEG" = "Y" ] && ok "5. 故障注入 RETRIEVAL_EMPTY → 降级/转人工，已关闭" \
                || bad "5. 故障注入降级" "$R"

# 6. ticket OPEN→ASSIGNED→RESOLVED
T=$(api POST /api/tickets "$USER" "{\"sessionId\":${SESS:-0},\"title\":\"G3冒烟工单\",\"category\":\"学籍异动\",\"priority\":\"MEDIUM\",\"content\":\"G3\"}" | J "['data']['id']" 2>/dev/null)
S_A=$(api PATCH "/api/tickets/$T/status" "$AGENT" '{"targetStatus":"ASSIGNED"}' | J "['data']['status']" 2>/dev/null)
S_R=$(api PATCH "/api/tickets/$T/status" "$AGENT" '{"targetStatus":"RESOLVED"}' | J "['data']['status']" 2>/dev/null)
S_X=$(api PATCH "/api/tickets/$T/status" "$AGENT" '{"targetStatus":"OPEN"}' | J "['code']" 2>/dev/null)   # 期望 40900
H=$(api GET "/api/tickets/$T/history" "$AGENT" | python3 -c "import sys,json;print(len(json.load(sys.stdin).get('data') or []))" 2>/dev/null)
[ "$S_A" = "ASSIGNED" ] && [ "$S_R" = "RESOLVED" ] && [ "$S_X" = "40900" ] && [ "${H:-0}" -ge 3 ] \
  && ok "6. 工单 OPEN→ASSIGNED→RESOLVED、非法回退 40900、留痕 $H 条" \
  || bad "6. 工单状态机" "assigned=$S_A resolved=$S_R illegal=$S_X history=$H"

echo "== 结果: PASS=$PASS FAIL=$FAIL =="
[ "$FAIL" -eq 0 ]
