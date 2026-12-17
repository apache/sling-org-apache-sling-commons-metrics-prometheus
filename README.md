[![Apache Sling](https://sling.apache.org/res/logos/sling.png)](https://sling.apache.org)

&#32;[![Build Status](https://ci-builds.apache.org/job/Sling/job/modules/job/sling-org-apache-sling-commons-metrics-prometheus/job/master/badge/icon)](https://ci-builds.apache.org/job/Sling/job/modules/job/sling-org-apache-sling-commons-metrics-prometheus/job/master/)&#32;[![Test Status](https://img.shields.io/jenkins/tests.svg?jobUrl=https://ci-builds.apache.org/job/Sling/job/modules/job/sling-org-apache-sling-commons-metrics-prometheus/job/master/)](https://ci-builds.apache.org/job/Sling/job/modules/job/sling-org-apache-sling-commons-metrics-prometheus/job/master/test/?width=800&height=600)&#32;[![Coverage](https://sonarcloud.io/api/project_badges/measure?project=apache_sling-org-apache-sling-commons-metrics-prometheus&metric=coverage)](https://sonarcloud.io/dashboard?id=apache_sling-org-apache-sling-commons-metrics-prometheus)&#32;[![Sonarcloud Status](https://sonarcloud.io/api/project_badges/measure?project=apache_sling-org-apache-sling-commons-metrics-prometheus&metric=alert_status)](https://sonarcloud.io/dashboard?id=apache_sling-org-apache-sling-commons-metrics-prometheus)&#32;[![Maven Central](https://maven-badges.herokuapp.com/maven-central/org.apache.sling/org.apache.sling.commons.metrics.prometheus/badge.svg)](https://search.maven.org/#search%7Cga%7C1%7Cg%3A%22org.apache.sling%22%20a%3A%22org.apache.sling.commons.metrics.prometheus%22) [![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](https://www.apache.org/licenses/LICENSE-2.0)

# Apache Sling Commons Prometheus Metrics Exporter

An [Apache Sling](https://sling.apache.org) bundle that exposes JVM metrics and
multiple Dropwizard Metrics 3 registries at `/metrics`. Optional
[Metrics 4 support](#metrics-4-via-sling-whiteboard) uses a separate adapter.

## Metrics 3 deployment

The exporter uses `simpleclient_dropwizard` for Metrics 3 and supports Prometheus
simpleclient versions through 0.10.0. Version 0.11.0 introduced tracer/OpenTelemetry
dependencies without the required OSGi bundle metadata. Do not replace the legacy
collector with a Metrics 4 build; use the adapter below.

Example Sling feature model:

```json
{
  "bundles": [
    { "id": "io.prometheus/simpleclient/0.10.0", "start-order": 20 },
    { "id": "io.prometheus/simpleclient_common/0.10.0", "start-order": 20 },
    { "id": "io.prometheus/simpleclient_servlet/0.10.0", "start-order": 20 },
    { "id": "io.prometheus/simpleclient_dropwizard/0.10.0", "start-order": 20 },
    { "id": "io.prometheus/simpleclient_hotspot/0.10.0", "start-order": 20 },
    { "id": "org.apache.sling/org.apache.sling.commons.metrics.prometheus/1.0-SNAPSHOT", "start-order": 20 }
  ]
}
```

## Metrics 4 via Sling Whiteboard

The adapter and its integration tests live in Sling Whiteboard's
`sling-metrics-prometheus-metrics4` module, in
[apache/sling-whiteboard#131](https://github.com/apache/sling-whiteboard/pull/131).
This repository builds only the exporter, which still owns `/metrics`. The
adapter contributes Metrics 4 registries through the shared Sling Commons Metrics
reporting view.

Keep the Metrics 3 deployment above and add:

- Java 17 or newer for the adapter.
- Sling Commons Metrics with the SLING-11500 reporting API from
  [apache/sling-org-apache-sling-commons-metrics#13](https://github.com/apache/sling-org-apache-sling-commons-metrics/pull/13).
- Dropwizard `metrics-core` 4.x alongside Metrics 3.
- The Whiteboard adapter bundle:
  `org.apache.sling:org.apache.sling.commons.metrics.prometheus.metrics4`.

**Wiring:** both Prometheus bundles must share a simpleclient package provider.
The exporter and Sling Commons Metrics must share a compatible Metrics 3 bundle;
upgrade and refresh older Metrics 3.1 wiring if necessary.

The shared view also feeds the Sling Web Console, which additionally requires
Jakarta Servlet and the Felix Inventory API. `/metrics` still uses `javax.servlet`.
Verify a known series from each Metrics version in the same scrape.

### Reporting behavior

- With the adapter's view service, `/metrics` reports both versions. Without it,
  standalone Metrics 3 reporting needs neither the adapter nor the reporting API.
- Renderable Metrics 4 readings take precedence for the same instrument. Stopping
  the adapter can restore a legacy value, which may look like a counter reset.
- Unhandled collection failures fail the scrape rather than return partial data.
  Individual unrenderable readings may fall back to another source; conflicting
  families may be omitted.

## Build and integration tests

For the adapter, use Java 17+ and separate checkouts containing the linked
SLING-11500 changes. Until compatible releases are available, build in this order:

```bash
# Sling Commons Metrics checkout
mvn clean install

# This exporter checkout
mvn clean install

# Sling Whiteboard checkout
mvn -f sling-metrics-prometheus-metrics4/pom.xml clean verify
```

The Whiteboard test runs both Metrics versions in embedded Felix, including
adapter stop/restart and servlet/inventory reporting. No Oak or AEM instance is
needed.
