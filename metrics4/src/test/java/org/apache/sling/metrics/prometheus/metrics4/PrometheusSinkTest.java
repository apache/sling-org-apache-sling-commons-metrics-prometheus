/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.sling.metrics.prometheus.metrics4;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import io.prometheus.client.Collector.MetricFamilySamples;
import org.junit.Assert;
import org.junit.Test;

/** Tests failure isolation and scalar conversion in {@link PrometheusSink}. */
public class PrometheusSinkTest {
    /** The warning limiter admits a new diagnostic only after the suppression interval. */
    @Test
    public void suppressesRepeatWarningsUntilTheNextInterval() {
        WarningLimiter warnings = new WarningLimiter();
        long minute = TimeUnit.MINUTES.toNanos(1);
        Assert.assertTrue(warnings.tryAcquire(0));
        Assert.assertFalse(warnings.tryAcquire(minute - 1));
        Assert.assertTrue(warnings.tryAcquire(minute));
        Assert.assertFalse(warnings.tryAcquire(minute));
    }

    /** A failed or unsupported gauge must not hide valid numeric and boolean series. */
    @Test
    public void keepsHealthySamplesWhenAGaugeFailsOrCannotBeRepresented() {
        Map<String, MetricFamilySamples> families = new LinkedHashMap<>();
        PrometheusSink sink = new PrometheusSink("oak", family -> families.putIfAbsent(family.name, family) == null);
        sink.gauge("failing", "Gauge", () -> {
            throw new IOException("Gauge unavailable");
        });
        sink.gauge("text", "Gauge", () -> "unrepresentable");
        sink.gauge("ready", "Gauge", () -> 12.5);
        sink.gauge("enabled", "Gauge", () -> false);

        Assert.assertEquals(Set.of("oak_ready", "oak_enabled"), families.keySet());
        Assert.assertEquals(12.5, families.get("oak_ready").samples.get(0).value, 0);
        Assert.assertEquals(0.0, families.get("oak_enabled").samples.get(0).value, 0);
    }

    /** A cancelled gauge preserves interruption without emitting a sample. */
    @Test
    public void preservesInterruptionWhenAGaugeIsCancelled() {
        Map<String, MetricFamilySamples> families = new LinkedHashMap<>();
        PrometheusSink sink = new PrometheusSink("oak", family -> families.putIfAbsent(family.name, family) == null);
        try {
            sink.gauge("cancelled", "Gauge", () -> {
                throw new InterruptedException("Gauge interrupted");
            });
            Assert.assertTrue(Thread.currentThread().isInterrupted());
            Assert.assertTrue(families.isEmpty());
        } finally {
            Thread.interrupted();
        }
    }
}
