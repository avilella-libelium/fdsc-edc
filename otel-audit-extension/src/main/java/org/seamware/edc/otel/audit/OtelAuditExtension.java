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
package org.seamware.edc.otel.audit;

import io.opentelemetry.api.logs.Logger;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.concurrent.Executors;
import okhttp3.OkHttpClient;
import org.eclipse.edc.connector.controlplane.contract.spi.event.contractnegotiation.ContractNegotiationEvent;
import org.eclipse.edc.connector.controlplane.transfer.spi.event.TransferProcessEvent;
import org.eclipse.edc.runtime.metamodel.annotation.Configuration;
import org.eclipse.edc.runtime.metamodel.annotation.Extension;
import org.eclipse.edc.runtime.metamodel.annotation.Inject;
import org.eclipse.edc.runtime.metamodel.annotation.Setting;
import org.eclipse.edc.runtime.metamodel.annotation.Settings;
import org.eclipse.edc.spi.event.EventRouter;
import org.eclipse.edc.spi.monitor.Monitor;
import org.eclipse.edc.spi.system.ServiceExtension;
import org.eclipse.edc.spi.system.ServiceExtensionContext;
import org.eclipse.edc.spi.system.configuration.Config;
import org.eclipse.edc.spi.types.TypeManager;
import org.eclipse.edc.web.spi.WebService;
import org.eclipse.edc.web.spi.configuration.PortMapping;
import org.eclipse.edc.web.spi.configuration.PortMappingRegistry;
import org.seamware.edc.otel.OtelCoreExtension;
import org.seamware.edc.otel.OwnParticipantId;

/**
 * Registers an {@link AuditEventSubscriber} that emits OpenTelemetry audit logs for every contract
 * negotiation and transfer process state transition and, with TMForum-backed stores, subscribes to
 * the TMForum product catalog events to audit asset and contract definition changes.
 */
@Extension(value = OtelAuditExtension.NAME)
public class OtelAuditExtension implements ServiceExtension {

  public static final String NAME = "OpenTelemetry Audit";

  private static final String DEFAULT_CACHE_SIZE = "10000";
  private static final String TMF_EVENTS_CONTEXT = "tmfevents";
  private static final int TMF_EVENTS_PORT = 8688;
  private static final String TMF_EVENTS_PATH = "/tmf-events";

  // same keys as TMFConfig, duplicated to keep this module independent of tmf-extension
  private static final String TMF_ENABLED_SETTING = "tmfExtension.enabled";
  private static final String TMF_PRODUCT_CATALOG_API_SETTING = "tmfExtension.productCatalogApi";
  private static final String HOSTNAME_SETTING = "edc.hostname";
  private static final String CALLBACK_URL_SETTING = "edc.otel.audit.catalog.callback-url";
  // no hyphen, so it can be set from an environment variable (e.g. a Kubernetes Secret)
  private static final String CALLBACK_SECRET_SETTING = "edc.otel.audit.catalog.secret";

  @Setting(
      key = "edc.otel.audit.enabled",
      description = "Enables OpenTelemetry audit logs for negotiation and transfer events",
      defaultValue = "true")
  private boolean enabled;

  @Setting(
      key = "edc.otel.audit.agreement-cache.size",
      description =
          "Max number of finalized agreements kept to add the shared agreement id and parties to"
              + " transfer records",
      defaultValue = DEFAULT_CACHE_SIZE)
  private int agreementCacheSize;

  @Setting(
      key = "edc.otel.audit.catalog.enabled",
      description = "Enables audit logs for catalog changes notified by TMForum",
      defaultValue = "true")
  private boolean catalogEnabled;

  @Setting(
      key = CALLBACK_URL_SETTING,
      description =
          "URL TMForum uses to deliver catalog events. Defaults to"
              + " http://<edc.hostname>:<web.http.tmfevents.port><web.http.tmfevents.path>."
              + " Catalog audit is skipped when neither this nor edc.hostname is set",
      required = false)
  private String catalogCallbackUrl;

  @Setting(
      key = CALLBACK_SECRET_SETTING,
      description =
          "Shared secret added to the callback URL and checked on every TMForum notification."
              + " Catalog audit is skipped when it is not set",
      required = false)
  private String catalogCallbackSecret;

  @Setting(
      key = "edc.otel.audit.catalog.retry-interval",
      description = "Seconds between retries when subscription to TMForum fails",
      defaultValue = "30")
  private long catalogRetryInterval;

  @Setting(
      key = "edc.otel.audit.catalog.unsubscribe",
      description =
          "Deletes the TMForum hub subscriptions created by this process on graceful shutdown. Turn"
              + " it off when several replicas share the callback URL",
      defaultValue = "true")
  private boolean catalogUnsubscribe;

  @Setting(
      key = "edc.otel.audit.catalog.dedup-cache.size",
      description = "Max number of TMForum events remembered to discard duplicated deliveries",
      defaultValue = DEFAULT_CACHE_SIZE)
  private int catalogDedupCacheSize;

  @Configuration private TmfEventsApiConfiguration tmfEventsApiConfiguration;

  @Inject private EventRouter eventRouter;

  @Inject private Logger otelLogger;

  @Inject private Clock clock;

  @Inject private OkHttpClient okHttpClient;

  @Inject private TypeManager typeManager;

  @Inject private WebService webService;

  @Inject private PortMappingRegistry portMappingRegistry;

  private TmfHubSubscriber hubSubscriber;

  @Override
  public String name() {
    return NAME;
  }

  @Override
  public void initialize(ServiceExtensionContext context) {
    var monitor = context.getMonitor();
    if (!OtelCoreExtension.isEnabled(context.getConfig())) {
      monitor.info("Otel Audit: disabled via " + OtelCoreExtension.ENABLED_SETTING);
      return;
    }
    var ownParticipantId = OwnParticipantId.from(context);
    if (enabled) {
      var subscriber =
          new AuditEventSubscriber(
              otelLogger,
              monitor,
              clock,
              ownParticipantId,
              new AgreementPartiesCache(agreementCacheSize));
      eventRouter.register(ContractNegotiationEvent.class, subscriber);
      eventRouter.register(TransferProcessEvent.class, subscriber);
    } else {
      monitor.info("Otel Audit: negotiation/transfer audit disabled via edc.otel.audit.enabled");
    }

    if (catalogEnabled) {
      initializeCatalogAudit(context, monitor, ownParticipantId);
    } else {
      monitor.info("Otel Audit: catalog audit disabled via edc.otel.audit.catalog.enabled");
    }

    monitor.info("Otel Audit Extension initialized successfully");
  }

  @Override
  public void start() {
    if (hubSubscriber != null) {
      hubSubscriber.start();
    }
  }

  @Override
  public void shutdown() {
    if (hubSubscriber != null) {
      hubSubscriber.stop();
    }
  }

  private void initializeCatalogAudit(
      ServiceExtensionContext context, Monitor monitor, OwnParticipantId ownParticipantId) {
    var config = context.getConfig();
    if (!config.getBoolean(TMF_ENABLED_SETTING, false)) {
      monitor.info(
          "Otel Audit: catalog audit skipped, it requires " + TMF_ENABLED_SETTING + "=true");
      return;
    }
    var productCatalogApi = config.getString(TMF_PRODUCT_CATALOG_API_SETTING, null);
    if (productCatalogApi == null) {
      monitor.warning(
          "Otel Audit: catalog audit skipped, " + TMF_PRODUCT_CATALOG_API_SETTING + " not set");
      return;
    }
    var callbackUrl = callbackUrl(config);
    if (callbackUrl == null) {
      // a localhost fallback would subscribe fine but TMForum could never deliver the events
      monitor.warning(
          "Otel Audit: catalog audit skipped, TMForum needs a reachable callback: set "
              + HOSTNAME_SETTING
              + " or "
              + CALLBACK_URL_SETTING);
      return;
    }
    if (catalogCallbackSecret == null || catalogCallbackSecret.isBlank()) {
      // without it anyone reaching the port could forge catalog audit records
      monitor.warning(
          "Otel Audit: catalog audit skipped, "
              + CALLBACK_SECRET_SETTING
              + " must be set to authenticate the TMForum callbacks");
      return;
    }
    var secret = catalogCallbackSecret.trim();

    var auditor =
        new TmfCatalogEventAuditor(
            otelLogger, monitor, clock, catalogDedupCacheSize, ownParticipantId);
    portMappingRegistry.register(
        new PortMapping(
            TMF_EVENTS_CONTEXT,
            tmfEventsApiConfiguration.port(),
            tmfEventsApiConfiguration.path()));
    webService.registerResource(
        TMF_EVENTS_CONTEXT,
        new TmfCatalogEventController(auditor, typeManager.getMapper(), monitor, secret));

    var executor =
        Executors.newScheduledThreadPool(
            TmfHubSubscriber.EVENT_TYPES.size(),
            runnable -> {
              var thread = new Thread(runnable, "otel-audit-tmf-hub");
              thread.setDaemon(true);
              return thread;
            });
    hubSubscriber =
        new TmfHubSubscriber(
            okHttpClient,
            typeManager.getMapper(),
            monitor,
            executor,
            productCatalogApi,
            withSecret(callbackUrl, secret),
            catalogRetryInterval,
            catalogUnsubscribe);
    // the secret is never logged
    monitor.info("Otel Audit: catalog audit via TMForum notifications, callback " + callbackUrl);
  }

  /** URL TMForum calls back, or {@code null} when neither it nor the hostname is configured. */
  private String callbackUrl(Config config) {
    if (catalogCallbackUrl != null && !catalogCallbackUrl.isBlank()) {
      return catalogCallbackUrl.trim();
    }
    var hostname = config.getString(HOSTNAME_SETTING, null);
    if (hostname == null || hostname.isBlank()) {
      return null;
    }
    return String.format(
        "http://%s:%d%s",
        hostname.trim(), tmfEventsApiConfiguration.port(), tmfEventsApiConfiguration.path());
  }

  /** Adds the secret as a query parameter, which TMForum sends back on every notification. */
  static String withSecret(String callbackUrl, String secret) {
    var separator = callbackUrl.contains("?") ? "&" : "?";
    return callbackUrl
        + separator
        + TmfCatalogEventController.SECRET_PARAM
        + "="
        + URLEncoder.encode(secret, StandardCharsets.UTF_8);
  }

  @Settings
  record TmfEventsApiConfiguration(
      @Setting(
              key = "web.http." + TMF_EVENTS_CONTEXT + ".port",
              description = "Port for the TMForum catalog events context",
              defaultValue = TMF_EVENTS_PORT + "")
          int port,
      @Setting(
              key = "web.http." + TMF_EVENTS_CONTEXT + ".path",
              description = "Path for the TMForum catalog events context",
              defaultValue = TMF_EVENTS_PATH)
          String path) {}
}
