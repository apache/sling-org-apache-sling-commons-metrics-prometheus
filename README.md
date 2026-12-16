[![Apache Sling](https://sling.apache.org/res/logos/sling.png)](https://sling.apache.org)

&#32;[![Build Status](https://ci-builds.apache.org/job/Sling/job/modules/job/sling-org-apache-sling-commons-metrics-prometheus/job/master/badge/icon)](https://ci-builds.apache.org/job/Sling/job/modules/job/sling-org-apache-sling-commons-metrics-prometheus/job/master/)&#32;[![Test Status](https://img.shields.io/jenkins/tests.svg?jobUrl=https://ci-builds.apache.org/job/Sling/job/modules/job/sling-org-apache-sling-commons-metrics-prometheus/job/master/)](https://ci-builds.apache.org/job/Sling/job/modules/job/sling-org-apache-sling-commons-metrics-prometheus/job/master/test/?width=800&height=600)&#32;[![Coverage](https://sonarcloud.io/api/project_badges/measure?project=apache_sling-org-apache-sling-commons-metrics-prometheus&metric=coverage)](https://sonarcloud.io/dashboard?id=apache_sling-org-apache-sling-commons-metrics-prometheus)&#32;[![Sonarcloud Status](https://sonarcloud.io/api/project_badges/measure?project=apache_sling-org-apache-sling-commons-metrics-prometheus&metric=alert_status)](https://sonarcloud.io/dashboard?id=apache_sling-org-apache-sling-commons-metrics-prometheus)&#32;[![Maven Central](https://maven-badges.herokuapp.com/maven-central/org.apache.sling/org.apache.sling.commons.metrics.prometheus/badge.svg)](https://search.maven.org/#search%7Cga%7C1%7Cg%3A%22org.apache.sling%22%20a%3A%22org.apache.sling.commons.metrics.prometheus%22) [![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](https://www.apache.org/licenses/LICENSE-2.0)

# Apache Sling Commons Prometheus Metrics Exporter

This module is part of the [Apache Sling](https://sling.apache.org) project.

This bundle exposes the collected metrics under the `/metrics` path and provides the following features:

- exports JVM metrics by default
- supports multiple `MetricRegistry` instances

## Deployment

The bundle is compatible with [prometheus/client-java](https://github.com/prometheus/client_java/)
versions up to 0.10.0. Version 0.11.0 introduced a mandatory dependency on opentelemetry-api,
which is not a valid OSGi bundle. The main exporter uses `simpleclient_dropwizard` with
Dropwizard Metrics 3. Do not replace it with a Metrics 4 build to add Metrics 4 registries.

A recommended feature model file for deploying this bundle and additional dependencies is

```json
  "bundles": [
    {
        "id": "io.prometheus/simpleclient/0.10.0",
        "start-order": 20
    },
    {
        "id": "io.prometheus/simpleclient_common/0.10.0",
        "start-order": 20
    },
    {
        "id": "io.prometheus/simpleclient_servlet/0.10.0",
        "start-order": 20
    },
    {
        "id": "io.prometheus/simpleclient_dropwizard/0.10.0",
        "start-order": 20
    },
    {
        "id": "io.prometheus/simpleclient_hotspot/0.10.0",
        "start-order": 20
    },
    {
        "id": "org.apache.sling/org.apache.sling.commons.metrics.prometheus/1.0-SNAPSHOT",
        "start-order": 20
    }
  ]
```

### Dropwizard Metrics 4 alongside Metrics 3

Keep the Dropwizard Metrics 3 bundles and install the optional companion from
[Sling Whiteboard](https://github.com/apache/sling-whiteboard/tree/master/sling-metrics-prometheus-metrics4).
Add `org.apache.sling:org.apache.sling.commons.metrics.prometheus.metrics4` and
Dropwizard `metrics-core` 4.x to the same OSGi framework. Upgrade Sling Commons
Metrics to a build containing the SLING-11500 reporting API before installing
the Java 17 companion. When the companion is active, `/metrics` reads both versions
through the view. Without an active companion, `/metrics` uses the standalone
Metrics 3 collector. A renderable Metrics 4 reading takes precedence over a
Metrics 3 reading for the same instrument. If the companion stops, the legacy
value can reappear under the same series name; that can look like a counter reset.
An unhandled collection failure returns an error rather than publishing partial data,
with or without the companion. Individual readings that cannot be rendered can
still fall back to another source. A conflicting sample from another native family
can also prevent a Metrics 4 family from being emitted.
Use one shared simpleclient package provider for both Prometheus bundles.
The exporter and Sling Commons Metrics must also wire to the same Metrics 3
bundle. If the exporter is still wired to Metrics 3.1, upgrade to a Metrics 3
version supported by Commons Metrics and refresh the exporter wiring before
enabling the companion. Otherwise, the shared view cannot see those registries.

The companion also exposes Metrics 4 registries to the Sling Web Console. The
Web Console path requires Jakarta Servlet and the Felix Inventory API, separate
from the `javax.servlet` API used by `/metrics`. After deployment, check for a
known series from each Metrics version in the same `/metrics` scrape.

Run the mixed-version integration test with
`mvn -f sling-metrics-prometheus-metrics4/pom.xml clean verify` from the Sling
Whiteboard checkout. Until the compatible versions are published, first run
`mvn install` in the Sling Commons Metrics and this exporter checkout to install
the SLING-11500 builds in the local Maven repository. The test
switches the companion on and off in Felix while leaving the producer registries
running. It exercises the real servlet and inventory services without requiring
an AEM instance.
