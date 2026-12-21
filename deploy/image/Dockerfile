# Copyright 2026 3eAI Labs Ltd
# SPDX-License-Identifier: BUSL-1.1
# The product's image: one NATS server and the engine program beside it, which stop together. Each image
# release names the NATS server release it carries. Built from the repository root after `make package`, which gives
# the engine the commit its build-information gauge names, by `make image IMAGE=zoumadi:<release>`: a build of a commit
# then gives the same image, its bases named by digest, and the files it copies and makes at the commit's time, until
# Alpine publishes a fix of a package the image takes.
ARG NATS_IMAGE=nats:2.15.4-alpine@sha256:fa092d225d8f01cf6a2e8dd0cb51f2dc9457a4cabc47996c18eb1c0bd79aa523
FROM ${NATS_IMAGE} AS nats

FROM eclipse-temurin:21.0.13.1_2-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70
ARG NATS_IMAGE
LABEL org.opencontainers.image.title="Zoumadi engine" \
      org.opencontainers.image.licenses="BUSL-1.1" \
      com.threeai.zoumadi.nats-server="${NATS_IMAGE}"
COPY --from=nats /usr/local/bin/nats-server /usr/local/bin/nats-server
COPY --chmod=u=rwX,go=rX licenses/Apache-2.0.txt /usr/share/licenses/nats-server/LICENSE
COPY --chmod=u=rwX,go=rX deploy/image/NOTICE /usr/share/licenses/nats-server/NOTICE
COPY --chmod=u=rwX,go=rX licenses/Apache-2.0.txt /usr/share/licenses/cibseven-bpmn-model/LICENSE
COPY --chmod=u=rwX,go=rX deploy/image/NOTICE-cibseven /usr/share/licenses/cibseven-bpmn-model/NOTICE
COPY --chmod=u=rwX,go=rX LICENSE LICENSE-AGPL-3.0 NOTICE /usr/share/licenses/zoumadi-engine/
COPY --chmod=u=rwX,go=rX deploy/image/THIRD-PARTY.txt /usr/share/licenses/third-party/THIRD-PARTY.txt
COPY --chmod=u=rwX,go=rX licenses /usr/share/licenses/third-party/licenses
COPY --chmod=u=rwX,go=rX engine/target/lib /opt/zoumadi/lib
COPY --chmod=u=rwX,go=rX engine/target/zoumadi-engine.jar /opt/zoumadi/zoumadi-engine.jar
COPY --chmod=u=rwX,go=rX deploy/image/entrypoint.sh /opt/zoumadi/entrypoint.sh
# A base is published with the Alpine packages of its day; the image takes their fixed releases, and is scanned with
# every candidate (`make scan`). The upgrade's log and the day `adduser` writes as the password's last change would
# make each day's build another image; they are left out.
# Each library's own LICENSE and NOTICE files, where its jar carries them, beside the inventory.
RUN apk upgrade --no-cache && rm -f /var/log/apk.log \
    && adduser -D -H -u 10001 zoumadi && sed -i -E 's/^(zoumadi:[^:]*:)[0-9]*:/\1:/' /etc/shadow \
    && mkdir -p /data && chown zoumadi /data \
    && chmod 0555 /opt/zoumadi/entrypoint.sh \
    && for jar in /opt/zoumadi/lib/*.jar; do \
         unzip -q -o "$jar" 'META-INF/LICENSE*' 'META-INF/NOTICE*' \
           -d "/usr/share/licenses/third-party/$(basename "$jar" .jar)" 2>/dev/null || true; \
       done
USER 10001
ENV ZOUMADI_START=engine \
    ZOUMADI_NATS_CONFIG=/etc/zoumadi/nats.conf
# Clients, routes, the server's monitoring, the engine's metrics.
EXPOSE 4222 6222 8222 9464
VOLUME /data
ENTRYPOINT ["/opt/zoumadi/entrypoint.sh"]
