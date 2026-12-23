package com.peregrine.admin.cdn;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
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
import java.util.Collections;
import java.util.List;

import static com.peregrine.commons.util.PerConstants.ASSETS;
import static com.peregrine.commons.util.PerConstants.CONTENT;
import static org.apache.commons.lang3.StringUtils.isBlank;
import static org.apache.commons.lang3.StringUtils.trimToEmpty;

/**
 * Per-tenant CDN publishing settings and the call to the CDN publish endpoint (see {@link CdnPublisher}).
 *
 * POST {publishEndpoint}?tenant={tenant} with header x-publish-key and body
 * {"purge": [...], "write": [...], "remove": [...]}; at most 500 paths per call (the purge groups go with the last
 * call, after every copy is written). Timeout 30 seconds, or 5 minutes for a call that writes assets, more than 50
 * paths; two retries.
 *
 * A theme install on author changes no page on the site by itself: the pages are rewritten with the new theme by
 * stkd-publish's deploy workflow, when the theme's scripts go live with them (see stkd-publish's
 * scripts/refresh-after-deploy.js), so the pages' HTML and the scripts they load change together.
 */
@Component(service = CdnPublisher.class, configurationPolicy = ConfigurationPolicy.REQUIRE)
@Designate(ocd = CdnPublisherService.Configuration.class, factory = true)
public class CdnPublisherService implements CdnPublisher {

    @ObjectClassDefinition(
            name = "Peregrine: CDN Publishing",
            description = "Per tenant: after each publish or unpublish, tells the CDN what changed. An empty publish"
                    + " endpoint only logs the notifications (dry run)."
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

    }

    static final int MAX_PATHS_PER_CALL = 500;
    private static final int ATTEMPTS = 3;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final Duration LONG_TIMEOUT = Duration.ofMinutes(5);
    private static final int MANY_PATHS = 50;

    private final Logger logger = LoggerFactory.getLogger(getClass());
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private String tenant;
    private boolean enabled;
    private String publishEndpoint;
    private String publishKey;

    @Activate
    @Modified
    void activate(final Configuration configuration) {
        tenant = trimToEmpty(configuration.tenant());
        publishEndpoint = trimToEmpty(configuration.publish_endpoint());
        publishKey = trimToEmpty(configuration.publish_key());
        enabled = configuration.enabled() && !tenant.isEmpty();
        if (configuration.enabled() && !enabled) {
            logger.error("CDN publishing is enabled but has no tenant: left off");
        } else if (enabled && publishEndpoint.isEmpty()) {
            logger.warn("CDN publishing for tenant '{}' has no publish endpoint: dry run, notifications are only logged", tenant);
        }

        if (enabled) {
            logger.info("CDN publishing for {}: endpoint {}", tenant, publishEndpoint.isEmpty() ? "(none: dry run)" : publishEndpoint);
        } else {
            logger.info("CDN publishing for '{}' is disabled", tenant);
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
                // Assets or many pages (a template's) take longer than a usual publish
                .timeout(writesAssets || write.size() > MANY_PATHS ? LONG_TIMEOUT : TIMEOUT)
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
