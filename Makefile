CARGO ?= cargo

.PHONY: all check test fmt fmt-check clippy verify verify-rust verify-macos verify-android server cli up down logs

all: check

check:
	$(CARGO) check --workspace

test:
	$(CARGO) test --workspace

fmt:
	$(CARGO) fmt --all

fmt-check:
	$(CARGO) fmt --all --check

clippy:
	$(CARGO) clippy --workspace --all-targets -- -D warnings

verify-rust: fmt-check clippy test

verify-macos:
	swift test --package-path apps/macos

verify-android:
	@if [ -z "$$JAVA_HOME" ]; then \
		for d in \
			/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home \
			/opt/homebrew/opt/openjdk/libexec/openjdk.jdk/Contents/Home \
			"/Applications/Android Studio.app/Contents/jbr/Contents/Home"; do \
			if [ -x "$$d/bin/java" ]; then JAVA_HOME="$$d"; export JAVA_HOME; break; fi; \
		done; \
	fi; \
	cd android && ./gradlew :app:testDebugUnitTest

verify: verify-rust verify-macos verify-android

server:
	$(CARGO) run -p cliprelay-server

cli-help:
	$(CARGO) run -p cliprelay-cli -- --help

up:
	cd deploy && docker compose up -d --build

down:
	cd deploy && docker compose down

logs:
	cd deploy && docker compose logs -f --tail=100
