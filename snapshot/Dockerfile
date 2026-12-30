# syntax=docker/dockerfile:1.7
# Image for the wiki snapshot job (run_snapshots.py + zim-tools + psql), issue #39.
# Build from this directory:  docker build -t hugmesh/wiki-snapshot snapshot/
#
# Multi-arch: python:3.13-slim and Debian's zim-tools and postgresql-client packages exist for
# amd64 and arm64, so the same Dockerfile builds for the x86 hosts and the ARM boards.
#
# The image holds no credential. psql reads the read-only database login from the libpq
# environment (PGHOST, PGUSER, PGPASSWORD, ...) that hugmesh-generator's CronJob sets from a
# Secret at run time.
FROM python:3.13-slim

RUN apt-get update \
    && apt-get install -y --no-install-recommends zim-tools postgresql-client \
    && rm -rf /var/lib/apt/lists/*

COPY export.sql plan.sql report.sql build_zim.py run_snapshots.py /opt/wiki-snapshot/

# Non-root. The snapshots volume the CronJob mounts must be writable by this uid.
RUN useradd --system --uid 10001 --no-create-home wikisnap
USER 10001

ENTRYPOINT ["python3", "-I", "/opt/wiki-snapshot/run_snapshots.py"]
