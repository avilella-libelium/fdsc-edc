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

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.logs.Logger;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.exporter.otlp.http.logs.OtlpHttpLogRecordExporter;
import io.opentelemetry.exporter.otlp.http.metrics.OtlpHttpMetricExporter;
import io.opentelemetry.exporter.otlp.logs.OtlpGrpcLogRecordExporter;
import io.opentelemetry.exporter.otlp.metrics.OtlpGrpcMetricExporter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.export.BatchLogRecordProcessor;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.export.MetricExporter;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import java.util.concurrent.TimeUnit;
import org.eclipse.edc.runtime.metamodel.annotation.Configuration;
import org.eclipse.edc.runtime.metamodel.annotation.Extension;
import org.eclipse.edc.runtime.metamodel.annotation.Provides;
import org.eclipse.edc.runtime.metamodel.annotation.Setting;
import org.eclipse.edc.runtime.metamodel.annotation.Settings;
import org.eclipse.edc.spi.monitor.Monitor;
import org.eclipse.edc.spi.system.ServiceExtension;
import org.eclipse.edc.spi.system.ServiceExtensionContext;
import org.eclipse.edc.spi.system.configuration.Config;

/**
 * Provides the OpenTelemetry {@link Logger} and {@link Meter} used by the audit and business
 * metrics extensions.
 *
 * <p>It honours the standard OpenTelemetry variables ({@code OTEL_EXPORTER_OTLP_ENDPOINT}, {@code
 * OTEL_EXPORTER_OTLP_PROTOCOL}, {@code OTEL_SERVICE_NAME}...), which EDC exposes as {@code otel.*}
 * settings. The SDK is not registered as global and ignores {@code OTEL_LOGS_EXPORTER} and {@code
 * OTEL_METRICS_EXPORTER}: those only configure the OpenTelemetry Java agent, and disablilng the
 * agent logs must not disable the audit logs.
 *
 * <p>Telemetry is opt-in ({@value #ENABLED_SETTING}): when disabled, no-op instances are
 * registered, so nothing is exported and the other OpenTelemetry extensions stay idle.
 */
@Provides({Logger.class, Meter.class})
@Extension(value = OtelCoreExtension.NAME)
public class OtelCoreExtension implements ServiceExtension {

  public static final String NAME = "OpenTelemetry Core";

  /** EDC setting holding the id of this connector, emitted as is (DID or not). */
  public static final String PARTICIPANT_ID_SETTING = "edc.participant.id";

  /** EDC setting that turns all OpenTelemetry extensions on. */
  public static final String ENABLED_SETTING = "edc.otel.enabled";

  private static final String DEFAULT_ENABLED = "false";

  /** Instrumentation scope of the audit log records, shared with participant-edc-connector. */
  static final String AUDIT_SCOPE_NAME = "edc-audit";

  /** Instrumentation scope of the business metrics. */
  static final String METRICS_SCOPE_NAME = "edc-otel";

  /** Max wait per signal for the last batch to be exported on shutdown. */
  private static final long SHUTDOWN_TIMEOUT_SECONDS = 10;

  @Configuration private OtelCoreConfig config;

  private Monitor monitor;
  private SdkLoggerProvider sdkLoggerProvider;
  private SdkMeterProvider sdkMeterProvider;

  @Override
  public String name() {
    return NAME;
  }

  @Override
  public void initialize(ServiceExtensionContext context) {
    monitor = context.getMonitor();
    if (!config.enabled()) {
      var noop = OpenTelemetry.noop();
      context.registerService(Logger.class, noop.getLogsBridge().get(AUDIT_SCOPE_NAME));
      context.registerService(Meter.class, noop.getMeter(METRICS_SCOPE_NAME));
      monitor.info("Otel Core: disabled via " + ENABLED_SETTING + ", no telemetry is exported");
      return;
    }
    var exportConfig = resolveExportConfig();
    var resource =
        OtlpExportConfig.resource(
            config.serviceName(),
            config.resourceAttributes(),
            config.serviceNamespace(),
            context.getRuntimeId(),
            participantId(context.getConfig()));

    monitor.info(
        String.format(
            "Otel Core: exporting as service '%s' over %s, logs to %s, metrics to %s",
            resource.getAttribute(OtlpExportConfig.SERVICE_NAME),
            exportConfig.protocol(),
            exportConfig.logsEndpoint(),
            exportConfig.metricsEndpoint()));

    sdkLoggerProvider =
        SdkLoggerProvider.builder()
            .setResource(resource)
            .addLogRecordProcessor(
                BatchLogRecordProcessor.builder(logExporter(exportConfig)).build())
            .build();

    sdkMeterProvider =
        SdkMeterProvider.builder()
            .setResource(resource)
            .registerMetricReader(
                PeriodicMetricReader.builder(metricExporter(exportConfig)).build())
            .build();

    var openTelemetry =
        OpenTelemetrySdk.builder()
            .setLoggerProvider(sdkLoggerProvider)
            .setMeterProvider(sdkMeterProvider)
            .build();

    Logger otelLogger = openTelemetry.getLogsBridge().get(AUDIT_SCOPE_NAME);
    context.registerService(Logger.class, otelLogger);

    Meter otelMeter = openTelemetry.getMeter(METRICS_SCOPE_NAME);
    context.registerService(Meter.class, otelMeter);

    monitor.info("Otel Core Extension initialized successfully");
  }

  @Override
  public void shutdown() {
    // shutdown() exports what is still buffered, but asynchronously: without waiting, the JVM may
    // exit before the last audit records leave
    if (sdkLoggerProvider != null) {
      awaitShutdown("logs", sdkLoggerProvider.shutdown());
    }
    if (sdkMeterProvider != null) {
      awaitShutdown("metrics", sdkMeterProvider.shutdown());
    }
  }

  private void awaitShutdown(String signal, CompletableResultCode result) {
    if (!result.join(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS).isSuccess()) {
      monitor.warning(
          "Otel Core: " + signal + " not fully exported on shutdown, last records may be lost");
    }
  }

  /**
   * Resolves the exporter configuration. An unsupported protocol falls back to the default one
   * instead of failing the connector startup: telemetry must never take the connector down.
   */
  private OtlpExportConfig resolveExportConfig() {
    try {
      return resolveExportConfigFor(config.otlpProtocol());
    } catch (IllegalArgumentException e) {
      monitor.warning(
          "Otel Core: " + e.getMessage() + ", falling back to the default OTLP protocol");
      return resolveExportConfigFor(null);
    }
  }

  private OtlpExportConfig resolveExportConfigFor(String protocol) {
    return OtlpExportConfig.resolve(
        protocol,
        config.otlpEndpoint(),
        config.otlpLogsEndpoint(),
        config.otlpMetricsEndpoint(),
        config.edcLogsEndpoint(),
        config.edcMetricsEndpoint());
  }

  /**
   * Whether telemetry is enabled ({@value #ENABLED_SETTING}). The other OpenTelemetry extensions
   * check it to stay idle, and not open the TMForum callback port, when it is disabled.
   */
  public static boolean isEnabled(Config config) {
    return config.getBoolean(ENABLED_SETTING, Boolean.parseBoolean(DEFAULT_ENABLED));
  }

  /** Id of this connector from {@value #PARTICIPANT_ID_SETTING}, or {@code null} when blank. */
  public static String participantId(Config config) {
    var value = config.getString(PARTICIPANT_ID_SETTING, null);
    return value == null || value.isBlank() ? null : value.trim();
  }

  private static LogRecordExporter logExporter(OtlpExportConfig config) {
    return switch (config.protocol()) {
      case GRPC -> OtlpGrpcLogRecordExporter.builder().setEndpoint(config.logsEndpoint()).build();
      case HTTP_PROTOBUF ->
          OtlpHttpLogRecordExporter.builder().setEndpoint(config.logsEndpoint()).build();
    };
  }

  private static MetricExporter metricExporter(OtlpExportConfig config) {
    return switch (config.protocol()) {
      case GRPC -> OtlpGrpcMetricExporter.builder().setEndpoint(config.metricsEndpoint()).build();
      case HTTP_PROTOBUF ->
          OtlpHttpMetricExporter.builder().setEndpoint(config.metricsEndpoint()).build();
    };
  }

  /** Exporter and resource settings, grouped as EDC injects them. */
  @Settings
  record OtelCoreConfig(
      @Setting(
              key = ENABLED_SETTING,
              description =
                  "Enables the OpenTelemetry audit logs and business metrics. When disabled"
                      + " nothing is exported",
              defaultValue = DEFAULT_ENABLED)
          boolean enabled,
      @Setting(
              key = "edc.otel.service.namespace",
              description =
                  "service.namespace resource attribute. A service.namespace entry in"
                      + " OTEL_RESOURCE_ATTRIBUTES takes precedence",
              required = false)
          String serviceNamespace,
      @Setting(
              key = "edc.otel.logs.endpoint",
              description =
                  "OTLP endpoint for log export. Overrides the standard"
                      + " OTEL_EXPORTER_OTLP_* variables",
              required = false)
          String edcLogsEndpoint,
      @Setting(
              key = "edc.otel.metrics.endpoint",
              description =
                  "OTLP endpoint for metric export. Overrides the standard"
                      + " OTEL_EXPORTER_OTLP_* variables",
              required = false)
          String edcMetricsEndpoint,
      @Setting(
              key = "otel.exporter.otlp.endpoint",
              description = "OTEL_EXPORTER_OTLP_ENDPOINT: base OTLP endpoint for logs and metrics",
              required = false)
          String otlpEndpoint,
      @Setting(
              key = "otel.exporter.otlp.logs.endpoint",
              description = "OTEL_EXPORTER_OTLP_LOGS_ENDPOINT: OTLP endpoint for logs",
              required = false)
          String otlpLogsEndpoint,
      @Setting(
              key = "otel.exporter.otlp.metrics.endpoint",
              description = "OTEL_EXPORTER_OTLP_METRICS_ENDPOINT: OTLP endpoint for metrics",
              required = false)
          String otlpMetricsEndpoint,
      @Setting(
              key = "otel.exporter.otlp.protocol",
              description = "OTEL_EXPORTER_OTLP_PROTOCOL: grpc or http/protobuf",
              defaultValue = "http/protobuf")
          String otlpProtocol,
      @Setting(
              key = "otel.service.name",
              description = "OTEL_SERVICE_NAME: service.name of the exported logs and metrics",
              required = false)
          String serviceName,
      @Setting(
              key = "otel.resource.attributes",
              description =
                  "OTEL_RESOURCE_ATTRIBUTES: extra resource attributes as" + " key=value,key=value",
              required = false)
          String resourceAttributes) {}
}
