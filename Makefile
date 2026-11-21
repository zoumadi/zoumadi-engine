# Copyright 2026 3eAI Labs Ltd
# SPDX-License-Identifier: BUSL-1.1
.DEFAULT_GOAL := help
# The commit the engine program is built from, which its build-information gauge names.
COMMIT ?= $(shell git rev-parse --short=8 HEAD 2>/dev/null || echo unknown)
# The time a build of the commit gives the files it makes: the commit's.
SOURCE_DATE_EPOCH ?= $(shell git log -1 --format=%ct 2>/dev/null || echo 0)
.PHONY: help verify package check-licenses image

help:
	@echo "Zoumadi Engine: make verify | package | check-licenses | image$(if $(MORE_TARGETS), | $(MORE_TARGETS))"

# The reactor (reactor/pom.xml, selected by .mvn/maven.config): the client and worker libraries and the engine
# program, with their tests.
verify:
	mvn -B -ntp clean verify -Dzoumadi.commit=$(COMMIT)

package:
	mvn -B -ntp package -Dzoumadi.commit=$(COMMIT)

# The licences: every source file's header, every third-party runtime dependency's licence, and the image's inventory
# of the libraries it ships (deploy/image/THIRD-PARTY.txt).
check-licenses:
	@bash scripts/check-licenses.sh

# The product's image (deploy/image) from the engine program `make package` left under engine/target, named IMAGE;
# DOCKER_BUILD_FLAGS adds to the build (--no-cache). A build of a commit gives the same image until Alpine publishes a
# fix of a package the image takes: the files the image copies and those the build makes take the commit's time, and
# the build records no provenance. Docker's classic image store does not rewrite the layers' times, so there a build
# gives another image.
IMAGE ?= zoumadi:dev
IMAGE_SOURCES := LICENSE LICENSE-AGPL-3.0 NOTICE licenses deploy/image engine/target/zoumadi-engine.jar engine/target/lib
image:
	@docker info -f '{{.DriverStatus}}' | grep -q io.containerd.snapshotter \
		|| echo "warning: not Docker's containerd image store; this build of the image is not reproducible" >&2
	@find $(IMAGE_SOURCES) -exec touch -h -d @$(SOURCE_DATE_EPOCH) {} + \
		|| echo "warning: the copied files' times were not set; this build of the image is not reproducible" >&2
	SOURCE_DATE_EPOCH=$(SOURCE_DATE_EPOCH) docker build --provenance=false \
		--output type=docker,rewrite-timestamp=true $(DOCKER_BUILD_FLAGS) -f deploy/image/Dockerfile -t $(IMAGE) .

-include internal.mk
