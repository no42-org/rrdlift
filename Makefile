# Copyright 2026 Ronny Trommer <ronny@no42.org>
# SPDX-License-Identifier: Apache-2.0
#
# ci-standard root Makefile. Identical across repos except the ECOSYSTEMS and NAME lines.
# Public targets are declared here with a ## description and implemented in mk/<ecosystem>.mk.
# Every target is a double-colon rule so several ecosystems can stack recipes on one name.

# One or more of: go rust maven gradle python node container
ECOSYSTEMS := maven container

.DEFAULT_GOAL := help
SHELL := /bin/sh
# The artifact name. Set it when it differs from the directory name.
NAME ?= rrdlift
ifeq ($(origin VERSION),undefined)
VERSION := $(or $(shell git describe --tags --match 'v*' --always --dirty 2>/dev/null | sed 's/^v//'),dev)
endif
COMMIT_RANGE ?= origin/main..HEAD
export NAME VERSION

.PHONY: help setup fmt fmt-check lint test build check commitlint audit sast release-build image image-push image-scan sbom clean checksums cache-info

help: ## List public targets
	@sed -nE 's/^([a-z-]+):+[^#]*## (.*)$$/\1|\2/p' $(firstword $(MAKEFILE_LIST)) | awk -F'|' '{printf "%-14s %s\n", $$1, $$2}'

setup:: ## Install pinned toolchain and dependencies
	@command -v mise >/dev/null 2>&1 || { echo "error: mise not found; install it first (https://mise.run)" >&2; exit 1; }
	@# A Forgejo runner exports GITHUB_TOKEN, valid for that instance only. mise and cargo-binstall would send it to
	@# api.github.com, get 401, and fall back to rate-limited anonymous calls or to building tools from source.
	@# MISE_GITHUB_TOKEN, when the repository defines it, still reaches mise.
	@if [ -n "$$GITHUB_TOKEN" ] && [ "$${GITHUB_SERVER_URL:-https://github.com}" != "https://github.com" ]; then env -u GITHUB_TOKEN mise install; else mise install; fi
fmt:: ## Format code in place
fmt-check:: ## Fail if fmt would change anything
lint:: ## Static analysis, workflow lint, secret scan
test:: ## Run tests, JUnit XML in build/reports/
build:: ## Build for the host platform into build/
check:: fmt-check lint test build ## PR gate: fmt-check lint test build
commitlint:: ## Validate commits in COMMIT_RANGE
audit:: ## Dependency vulnerability check
sast:: ## Static security analysis
release-build:: ## Cross-platform artifacts and checksums into dist/
	@rm -rf dist
image:: ## Build the container image
image-push:: ## Build PLATFORMS and push the image
image-scan:: ## Scan the container image
sbom:: ## CycloneDX SBOM of the tree into dist/
clean:: ## Remove build/ and dist/

include $(foreach e,$(ECOSYSTEMS),mk/$(e).mk) mk/common.mk

.PHONY: fixtures
# Regenerates the committed RRD fixtures; needs Docker with arm64 and amd64 support.
fixtures:
	sh src/test/fixtures/generate.sh

# Maven Central goes through a caching mirror when MAVEN_MIRROR_USER and MAVEN_MIRROR_TOKEN are set.
# Without them (forks, Dependabot) builds use Maven Central directly.
# -gs keeps the developer's own ~/.m2/settings.xml in effect. The MVNW_* variables route the wrapper download too.
MAVEN_MIRROR_URL ?= https://mvn.cdn.pkyrd.eu/central
ifneq ($(and $(MAVEN_MIRROR_USER),$(MAVEN_MIRROR_TOKEN)),)
MAVEN_MIRROR_VARS := MAVEN_ARGS MAVEN_MIRROR_URL MVNW_REPOURL MVNW_USERNAME MVNW_PASSWORD
export MAVEN_ARGS := -gs .mvn/mirror-settings.xml
export MAVEN_MIRROR_URL
export MVNW_REPOURL := $(MAVEN_MIRROR_URL)
export MVNW_USERNAME := $(MAVEN_MIRROR_USER)
export MVNW_PASSWORD := $(MAVEN_MIRROR_TOKEN)
endif

.PHONY: maven-mirror-env
# NAME=value lines for $GITHUB_ENV, so Maven runs that make does not start (CodeQL) use the mirror too.
# Prints nothing without credentials.
maven-mirror-env:
	@$(foreach v,$(MAVEN_MIRROR_VARS),echo '$(v)=$($(v))';)

.PHONY: fuzz
# Fuzzes the native RRD reader for five minutes. A finding fails the run and lands as a regression input under
# src/test/resources, where `make test` replays it.
fuzz:
	JAZZER_FUZZ=1 $(MVN) $(MVN_FLAGS) test -Dtest=NativeRrdtoolReaderFuzzTest
