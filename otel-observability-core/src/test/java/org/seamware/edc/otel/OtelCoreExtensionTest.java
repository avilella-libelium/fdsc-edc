/*
 * Copyright 2025 Seamless Middleware Technologies S.L and/or its affiliates
 * and other contributors as indicated by the @author tags.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.seamware.edc.otel;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.opentelemetry.api.logs.Logger;
import io.opentelemetry.api.metrics.Meter;
import java.util.Map;
import org.eclipse.edc.spi.monitor.Monitor;
import org.eclipse.edc.spi.system.ServiceExtensionContext;
import org.eclipse.edc.spi.system.configuration.ConfigFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

public class OtelCoreExtensionTest {

  @Test
  void disabledTelemetryRegistersNoopInstancesAndExportsNothing() throws Exception {
    var context = mock(ServiceExtensionContext.class);
    var monitor = mock(Monitor.class);
    when(context.getMonitor()).thenReturn(monitor);
    var extension = new OtelCoreExtension();
    setConfig(extension, config(false));

    extension.initialize(context);

    verify(context).registerService(eq(Logger.class), any(Logger.class));
    verify(context).registerService(eq(Meter.class), any(Meter.class));
    verify(monitor).info(contains("disabled via " + OtelCoreExtension.ENABLED_SETTING));
    assertDoesNotThrow(extension::shutdown);
  }

  @ParameterizedTest
  @CsvSource({",false", "false,false", "true,true"})
  void telemetryIsOptIn(String value, boolean expected) {
    var settings = value == null ? Map.<String, String>of() : Map.of("edc.otel.enabled", value);

    assertEquals(expected, OtelCoreExtension.isEnabled(ConfigFactory.fromMap(settings)));
  }

  private static OtelCoreExtension.OtelCoreConfig config(boolean enabled) {
    return new OtelCoreExtension.OtelCoreConfig(
        enabled, null, null, null, null, null, null, "http/protobuf", null, null);
  }

  // EDC sets @Configuration fields by reflection
  private static void setConfig(
      OtelCoreExtension extension, OtelCoreExtension.OtelCoreConfig config) throws Exception {
    var field = OtelCoreExtension.class.getDeclaredField("config");
    field.setAccessible(true);
    field.set(extension, config);
  }
}
