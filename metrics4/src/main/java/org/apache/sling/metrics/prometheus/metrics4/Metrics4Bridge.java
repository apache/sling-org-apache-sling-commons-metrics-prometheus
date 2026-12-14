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

import java.util.ArrayList;
import java.util.Hashtable;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.codahale.metrics.MetricRegistry;
import io.prometheus.client.Collector;
import org.apache.sling.commons.metrics.reporting.MetricSource;
import org.osgi.framework.BundleContext;
import org.osgi.framework.Constants;
import org.osgi.framework.ServiceReference;
import org.osgi.framework.ServiceRegistration;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.util.tracker.ServiceTracker;
import org.osgi.util.tracker.ServiceTrackerCustomizer;

/** Publishes Metrics 4 registries for both the Sling Web Console and Prometheus. */
@Component(service = Collector.class, immediate = true, property = "sling.metrics.prometheus.extension:Boolean=true")
public final class Metrics4Bridge extends Collector {
    private final ServiceTracker<MetricRegistry, Published> tracker;

    /**
     * Tracks registries from this bundle's Metrics 4 class space.
     * @param context this component's bundle context
     */
    @Activate
    public Metrics4Bridge(BundleContext context) {
        if (context == null) {
            throw new IllegalArgumentException("Bundle context is required to track Metrics 4 registries");
        }
        tracker = new ServiceTracker<>(context, MetricRegistry.class, new RegistryServices(context));
        tracker.open();
    }

    @Deactivate
    void deactivate() {
        tracker.close();
    }

    /** {@inheritDoc} */
    @Override
    public List<MetricFamilySamples> collect() {
        Map<String, MetricFamilySamples> families = new LinkedHashMap<>();
        Set<String> names = new HashSet<>();
        tracker.getTracked().values().forEach(published -> {
            String name = (String) published.reference.getProperty(MetricSource.NAME);
            if (names.add(name)) {
                published.source.collect(new PrometheusSink(name, families));
            }
        });
        return new ArrayList<>(families.values());
    }

    private static Hashtable<String, Object> metadata(ServiceReference<MetricRegistry> reference) {
        Hashtable<String, Object> properties = new Hashtable<>();
        Object serviceId = reference.getProperty(Constants.SERVICE_ID);
        Object name = reference.getProperty(MetricSource.NAME);
        properties.put(MetricSource.NAME,
                name instanceof String logicalName && !logicalName.isBlank() ? logicalName : "registry-" + serviceId);
        properties.put(MetricSource.ORIGINAL_SERVICE_ID, serviceId);
        properties.put(MetricSource.PRIORITY, 4);
        Object ranking = reference.getProperty(Constants.SERVICE_RANKING);
        if (ranking instanceof Integer) {
            properties.put(Constants.SERVICE_RANKING, ranking);
        }
        return properties;
    }

    private static final class RegistryServices implements ServiceTrackerCustomizer<MetricRegistry, Published> {
        private final BundleContext context;

        private RegistryServices(BundleContext context) {
            this.context = context;
        }

        @Override
        public Published addingService(ServiceReference<MetricRegistry> reference) {
            MetricRegistry registry = context.getService(reference);
            if (registry == null) {
                return null;
            }
            try {
                RegistrySource source = new RegistrySource(registry);
                Hashtable<String, Object> properties = metadata(reference);
                return new Published(source, context.registerService(MetricSource.class, source, properties));
            } catch (RuntimeException | LinkageError e) {
                context.ungetService(reference);
                throw e;
            }
        }

        @Override
        public void modifiedService(ServiceReference<MetricRegistry> reference, Published published) {
            Hashtable<String, Object> properties;
            do {
                properties = metadata(reference);
                published.registration.setProperties(properties);
                // A concurrent notification can publish newer metadata while this one is in flight.
            } while (!properties.equals(metadata(reference)));
        }

        @Override
        public void removedService(ServiceReference<MetricRegistry> reference, Published published) {
            try {
                published.registration.unregister();
            } finally {
                context.ungetService(reference);
            }
        }
    }

    private static final class Published {
        private final RegistrySource source;
        private final ServiceRegistration<MetricSource> registration;
        private final ServiceReference<MetricSource> reference;

        private Published(RegistrySource source, ServiceRegistration<MetricSource> registration) {
            this.source = source;
            this.registration = registration;
            this.reference = registration.getReference();
        }
    }
}
