.PHONY: install typecheck test server apk preflight
install:
	bun install
typecheck:
	bun run --filter '*' typecheck
test:
	bun test sdk/bun/tests server/tests cli/tests simp-mcp/tests
server:
	bun --cwd server src/main.ts
apk:
	tools/make-apk.sh --brand $${BRAND:-simp} --features $${FEATURES:-sms,voice}
preflight:
	tools/check-device.sh
