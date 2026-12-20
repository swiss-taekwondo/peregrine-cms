package com.peregrine.admin.cdn;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.sling.api.resource.observation.ResourceChange;
import org.apache.sling.api.resource.observation.ResourceChangeListener;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceRegistration;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Modified;
import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.AttributeType;
import org.osgi.service.metatype.annotations.Designate;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Dictionary;
import java.util.Hashtable;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static com.peregrine.commons.util.PerConstants.ASSETS;
import static com.peregrine.commons.util.PerConstants.CONTENT;
import static org.apache.commons.lang3.StringUtils.isBlank;
import static org.apache.commons.lang3.StringUtils.trimToEmpty;

/**
 * Per-tenant CDN publishing settings and the call to the CDN publish endpoint (see {@link CdnPublisher}).
 *
 * POST {publishEndpoint}?tenant={tenant} with header x-publish-key and body
 * {"purge": [...], "write": [...], "remove": [...]}; at most 500 paths per call (the purge groups go with the last
 * call, after every copy is written). Timeout 30 seconds, or 5 minutes for a call that writes assets; two retries.
 *
 * Theme deploys: while enabled, it also watches the theme paths (by default /apps/{tenant} and /etc/felibs/{tenant};
 * for stkd /apps/stkdtheme and /etc/felibs/stkdtheme: components, CSS inlined into pages, the navigation links and the
 * icon sprite). Once changes there have stopped for {@value #THEME_QUIET_SECONDS} seconds (a package install writes many
 * nodes), it sends one notification that purges pages and writes the shared pages, so every page is re-rendered with
 * the new theme: the shared pages at once, the others on their next visit.
 */
// immediate: the theme watcher must run from the moment the config exists, not only after the first publish uses
// the service
@Component(service = CdnPublisher.class, configurationPolicy = ConfigurationPolicy.REQUIRE, immediate = true)
@Designate(ocd = CdnPublisherService.Configuration.class, factory = true)
public class CdnPublisherService implements CdnPublisher {

    @ObjectClassDefinition(
            name = "Peregrine: CDN Publishing",
            description = "Per tenant: after each publish or unpublish, and after a theme deploy, tells the CDN what"
                    + " changed. An empty publish endpoint only logs the notifications (dry run)."
    )
    @interface Configuration {
        @AttributeDefinition(name = "Tenant", description = "Tenant name, e.g. stkd")
        String tenant();

        @AttributeDefinition(name = "Enabled", description = "Turns the CDN publishing flow on for this tenant")
        boolean enabled() default false;

        @AttributeDefinition(
                name = "Publish Endpoint",
                description = "CDN publish endpoint, e.g. https://author.taekwondo.ch/extension/cdn/publish. Leave it"
                        + " empty for a dry run: each notification is only written to the log"
        )
        String publish_endpoint() default "";

        @AttributeDefinition(name = "Publish Key", description = "Sent as x-publish-key", type = AttributeType.PASSWORD)
        String publish_key() default "";

        @AttributeDefinition(
                name = "Shared Pages",
                description = "Pages written whenever a template or any object is published, as content paths without"
                        + " extension, e.g. /content/stkd/pages/home"
        )
        String[] shared_paths() default {};

        @AttributeDefinition(
                name = "Page Assets",
                description = "Asset folders or files under /content that pages read while rendering (theme files belong"
                        + " in Theme Paths): publishing one purges pages and writes the shared pages. Usually empty"
        )
        String[] page_asset_paths() default {};

        @AttributeDefinition(
                name = "Theme Paths",
                description = "Where theme deploys write (components, CSS, theme files such as the navigation links and icon sprite), e.g."
                        + " /apps/stkdtheme and /etc/felibs/stkdtheme: a change there refreshes every page. Empty:"
                        + " /apps/<tenant> and /etc/felibs/<tenant>"
        )
        String[] theme_paths() default {};
    }

    static final int MAX_PATHS_PER_CALL = 500;
    private static final int ATTEMPTS = 3;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final Duration ASSET_TIMEOUT = Duration.ofMinutes(5);
    static final long THEME_QUIET_SECONDS = 30;

    private final Logger logger = LoggerFactory.getLogger(getClass());
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
        final Thread thread = new Thread(runnable, "cdn-theme-refresh");
        thread.setDaemon(true);
        return thread;
    });

    private ServiceRegistration<ResourceChangeListener> themeListener;
    private ScheduledFuture<?> pendingThemeRefresh;

    private String tenant;
    private boolean enabled;
    private String publishEndpoint;
    private String publishKey;
    private List<String> sharedPaths = Collections.emptyList();
    private List<String> pageAssetPaths = Collections.emptyList();
    private List<String> themePaths = Collections.emptyList();

    @Activate
    @Modified
    void activate(final Configuration configuration, final BundleContext bundleContext) {
        tenant = trimToEmpty(configuration.tenant());
        publishEndpoint = trimToEmpty(configuration.publish_endpoint());
        publishKey = trimToEmpty(configuration.publish_key());
        sharedPaths = Arrays.stream(Objects.requireNonNullElse(configuration.shared_paths(), new String[0]))
                .map(String::trim)
                .filter(path -> !path.isEmpty())
                .map(path -> path.replaceAll("\\.html$", ""))
                .collect(Collectors.toList());
        pageAssetPaths = Arrays.stream(Objects.requireNonNullElse(configuration.page_asset_paths(), new String[0]))
                .map(String::trim)
                .filter(path -> !path.isEmpty())
                .map(path -> path.replaceAll("/$", ""))
                .collect(Collectors.toList());
        themePaths = Arrays.stream(Objects.requireNonNullElse(configuration.theme_paths(), new String[0]))
                .map(String::trim)
                .filter(path -> !path.isEmpty())
                .map(path -> path.replaceAll("/$", ""))
                .collect(Collectors.toList());
        if (themePaths.isEmpty()) {
            themePaths = List.of("/apps/" + tenant, "/etc/felibs/" + tenant);
        }
        enabled = configuration.enabled() && !tenant.isEmpty();
        if (configuration.enabled() && !enabled) {
            logger.error("CDN publishing is enabled but has no tenant: left off");
        } else if (enabled && publishEndpoint.isEmpty()) {
            logger.warn("CDN publishing for tenant '{}' has no publish endpoint: dry run, notifications are only logged", tenant);
        }

        unregisterThemeListener();
        if (enabled) {
            final Dictionary<String, Object> properties = new Hashtable<>();
            properties.put(ResourceChangeListener.PATHS, themePaths.toArray(new String[0]));
            properties.put(ResourceChangeListener.CHANGES, new String[]{"ADDED", "CHANGED", "REMOVED"});
            themeListener = bundleContext.registerService(ResourceChangeListener.class, this::themeChanged, properties);
            logger.info("CDN publishing for {}: endpoint {}, watching theme paths {}", tenant,
                    publishEndpoint.isEmpty() ? "(none: dry run)" : publishEndpoint, themePaths);
        } else {
            logger.info("CDN publishing for '{}' is disabled", tenant);
        }
    }

    @Deactivate
    void deactivate() {
        unregisterThemeListener();
        scheduler.shutdownNow();
    }

    private void unregisterThemeListener() {
        if (themeListener != null) {
            try {
                themeListener.unregister();
            } catch (final IllegalStateException e) {
                // already unregistered
            }
            themeListener = null;
        }
    }

    /** Restarts the quiet period on every change, so a package install leads to a single refresh. */
    private synchronized void themeChanged(final List<ResourceChange> changes) {
        if (pendingThemeRefresh == null || pendingThemeRefresh.isDone()) {
            logger.info("Theme of {} changed ({}...): refreshing every page once changes stop for {} s",
                    tenant, changes.isEmpty() ? "" : changes.get(0).getPath(), THEME_QUIET_SECONDS);
        } else {
            pendingThemeRefresh.cancel(false);
        }

        pendingThemeRefresh = scheduler.schedule(this::refreshAllPages, THEME_QUIET_SECONDS, TimeUnit.SECONDS);
    }

    private void refreshAllPages() {
        final CdnChanges changes = new CdnChanges(this);
        changes.allPagesChanged();
        if (!publish(changes)) {
            logger.error("Theme refresh of {} could not reach the CDN: pages keep their old theme until the next"
                    + " template or object publish", tenant);
        }
    }

    @Override
    public String getTenant() {
        return tenant;
    }

    @Override
    public boolean isEnabled() {
        return enabled;
    }

    @Override
    public boolean isDryRun() {
        return publishEndpoint.isEmpty();
    }

    @Override
    public List<String> getSharedPaths() {
        return sharedPaths;
    }

    @Override
    public List<String> getPageAssetPaths() {
        return pageAssetPaths;
    }

    @Override
    public boolean publish(final CdnChanges changes) {
        if (changes.isEmpty()) {
            logger.info("CDN publish for {}: nothing the CDN serves changed, not sent", tenant);
            return true;
        }

        final long started = System.currentTimeMillis();
        final List<String[]> paths = new ArrayList<>();
        changes.getWrite().forEach(path -> paths.add(new String[]{"write", path}));
        changes.getRemove().forEach(path -> paths.add(new String[]{"remove", path}));
        final int calls = Math.max(1, (paths.size() + MAX_PATHS_PER_CALL - 1) / MAX_PATHS_PER_CALL);
        boolean ok = true;
        for (int call = 0; call < calls; call++) {
            final List<String[]> chunk = paths.subList(call * MAX_PATHS_PER_CALL, Math.min(paths.size(), (call + 1) * MAX_PATHS_PER_CALL));
            final boolean last = call == calls - 1;
            ok &= send(chunk, last ? changes.getPurge() : Collections.emptyList());
        }

        logger.info("CDN publish for {}: {} write, {} remove in {} call(s), {} in {} ms", tenant, changes.getWrite().size(),
                changes.getRemove().size(), calls, ok ? "done" : "FAILED", System.currentTimeMillis() - started);
        return ok;
    }

    private boolean send(final List<String[]> paths, final List<String> purge) {
        final ObjectNode body = mapper.createObjectNode();
        purge.forEach(body.putArray("purge")::add);
        final var write = body.putArray("write");
        final var remove = body.putArray("remove");
        boolean writesAssets = false;
        final String assetsRoot = "/" + CONTENT + "/" + tenant + "/" + ASSETS + "/";
        for (final String[] entry : paths) {
            if ("write".equals(entry[0])) {
                write.add(entry[1]);
                writesAssets |= entry[1].startsWith(assetsRoot) && !entry[1].endsWith(".dir.json");
            } else {
                remove.add(entry[1]);
            }
        }

        final String json;
        try {
            json = mapper.writeValueAsString(body);
        } catch (final Exception e) {
            logger.error("Could not build the CDN publish request", e);
            return false;
        }

        if (publishEndpoint.isEmpty()) {
            logger.info("CDN publish for {} (dry run, not sent): {}", tenant, json);
            return true;
        }

        logger.debug("CDN publish for {}: {}", tenant, json);
        final HttpRequest.Builder request = HttpRequest.newBuilder()
                .uri(URI.create(publishEndpoint + (publishEndpoint.contains("?") ? "&" : "?")
                        + "tenant=" + URLEncoder.encode(tenant, StandardCharsets.UTF_8)))
                .header("Content-Type", "application/json")
                .timeout(writesAssets ? ASSET_TIMEOUT : TIMEOUT)
                .POST(HttpRequest.BodyPublishers.ofString(json));
        if (!isBlank(publishKey)) {
            request.header("x-publish-key", publishKey);
        }

        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            try {
                final HttpResponse<String> response = httpClient.send(request.build(), HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() / 100 == 2) {
                    logger.info("CDN publish for {}: {} write, {} remove, purge {} -> HTTP {}",
                            tenant, write.size(), remove.size(), purge, response.statusCode());
                    return true;
                }

                logger.warn("CDN publish for {} attempt {}/{} failed: HTTP {} {}", tenant, attempt, ATTEMPTS,
                        response.statusCode(), response.body());
                if (response.statusCode() / 100 == 4 && response.statusCode() != 429) {
                    return false; // a bad request or key doesn't get better by retrying
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (final Exception e) {
                logger.warn("CDN publish for {} attempt {}/{} failed: {}", tenant, attempt, ATTEMPTS, e.toString());
            }

            if (attempt < ATTEMPTS) {
                try {
                    Thread.sleep(1000L * attempt);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }

        logger.error("CDN publish for {} failed after {} attempts: the site keeps its old copies until the next publish",
                tenant, ATTEMPTS);
        return false;
    }
}
