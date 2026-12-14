/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.sling.metrics.prometheus.metrics4;

import java.util.Hashtable;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.codahale.metrics.MetricRegistry;
import org.apache.felix.framework.FrameworkFactory;
import org.apache.sling.commons.metrics.reporting.MetricSource;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.osgi.framework.BundleContext;
import org.osgi.framework.Constants;
import org.osgi.framework.ServiceEvent;
import org.osgi.framework.ServiceReference;
import org.osgi.framework.ServiceRegistration;
import org.osgi.framework.launch.Framework;

/** Tests metadata consistency across the two reporting paths in {@link Metrics4Bridge}. */
public class Metrics4BridgeTest {
    @Rule
    public final TemporaryFolder storage = new TemporaryFolder();

    @Test
    public void usesLatestPublishedNameAfterOverlappingNotifications() throws Exception {
        Framework framework = new FrameworkFactory().newFramework(Map.of(
                Constants.FRAMEWORK_STORAGE, storage.newFolder().getAbsolutePath(),
                Constants.FRAMEWORK_SYSTEMPACKAGES_EXTRA,
                "com.codahale.metrics,org.apache.sling.commons.metrics.reporting"));
        framework.start();
        try {
            BundleContext context = framework.getBundleContext();
            MetricRegistry registry = new MetricRegistry();
            registry.counter("operations").inc();
            ServiceRegistration<MetricRegistry> producer =
                    context.registerService(MetricRegistry.class, registry, named("initial"));
            Metrics4Bridge bridge = new Metrics4Bridge(context);
            CountDownLatch firstPublished = new CountDownLatch(1);
            CountDownLatch releaseFirst = new CountDownLatch(1);
            ExecutorService threads = Executors.newFixedThreadPool(2);
            try {
                context.addServiceListener(event -> {
                    if (event.getType() == ServiceEvent.MODIFIED
                            && "first".equals(event.getServiceReference().getProperty(MetricSource.NAME))) {
                        firstPublished.countDown();
                        awaitRelease(releaseFirst);
                    }
                }, "(objectClass=" + MetricSource.class.getName() + ")");
                Future<?> first = threads.submit(() -> producer.setProperties(named("first")));
                try {
                    Assert.assertTrue(firstPublished.await(5, TimeUnit.SECONDS));
                    threads.submit(() -> producer.setProperties(named("last"))).get(5, TimeUnit.SECONDS);
                } finally {
                    releaseFirst.countDown();
                }
                first.get(5, TimeUnit.SECONDS);
                ServiceReference<MetricSource> projected = context.getServiceReference(MetricSource.class);
                Assert.assertEquals("last", projected.getProperty(MetricSource.NAME));
                Assert.assertEquals(List.of("last_operations"), bridge.collect().stream()
                        .map(family -> family.name).toList());
            } finally {
                threads.shutdownNow();
                try {
                    Assert.assertTrue(threads.awaitTermination(5, TimeUnit.SECONDS));
                } finally {
                    bridge.deactivate();
                }
            }
        } finally {
            framework.stop();
            framework.waitForStop(TimeUnit.SECONDS.toMillis(10));
        }
    }

    private static Hashtable<String, Object> named(String name) {
        return new Hashtable<>(Map.of(MetricSource.NAME, name));
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            if (!release.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting to release the first modification");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted waiting for the first modification", e);
        }
    }
}
