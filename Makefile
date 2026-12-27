.PHONY: install typecheck test test-python test-go test-all server apk preflight
install:
	bun install
typecheck:
	bun run --filter '*' typecheck
test:
	bun test sdk/js/tests server/tests cli/tests simp-mcp/tests
test-python:
	cd sdk/python && uv run pyright && uv run pytest
test-go:
	cd sdk/go && go vet ./... && go test -race -count=1 ./...
test-all: typecheck test test-python test-go
server:
	bun --cwd server src/main.ts
apk:
	tools/make-apk.sh --brand "$${BRAND:-simp}" --features "$${FEATURES:-sms,voice,notifications,signals,ui,screen,data}"
preflight:
	tools/check-device.sh
