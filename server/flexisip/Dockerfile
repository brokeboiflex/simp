FROM debian:bookworm-slim

# Official, signed Belledonne package repository. Run only the SIP proxy.
ARG FLEXISIP_VERSION=2.6.2-1
RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates curl gnupg \
    && curl -fsSL https://download.linphone.org/snapshots/debian/keyring.gpg \
       | gpg --dearmor -o /usr/share/keyrings/belledonne-archive-keyring.gpg \
    && echo 'deb [arch=amd64 signed-by=/usr/share/keyrings/belledonne-archive-keyring.gpg] https://download.linphone.org/snapshots/debian bookworm stable' \
       > /etc/apt/sources.list.d/belledonne.list \
    && apt-get update \
    && apt-get install -y --no-install-recommends bc-flexisip=${FLEXISIP_VERSION} \
    && apt-get purge -y --auto-remove curl gnupg \
    && rm -rf /var/lib/apt/lists/*

ENTRYPOINT ["/opt/belledonne-communications/bin/flexisip"]
CMD ["--server", "proxy", "--config", "/etc/flexisip/flexisip.conf"]
