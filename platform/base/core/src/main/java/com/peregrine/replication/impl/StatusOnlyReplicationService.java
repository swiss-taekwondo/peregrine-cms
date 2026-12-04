package com.peregrine.replication.impl;

import com.peregrine.reference.ReferenceLister;
import com.peregrine.render.RenderService;
import com.peregrine.replication.Replication;
import org.apache.sling.api.resource.Resource;
import org.apache.sling.api.resource.ResourceResolver;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Modified;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.Designate;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;

import javax.jcr.RepositoryException;
import javax.jcr.Session;
import java.io.File;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.regex.Pattern;

import static com.peregrine.commons.ResourceUtils.findResolver;
import static com.peregrine.commons.util.PerConstants.JCR_CONTENT;
import static com.peregrine.commons.util.PerUtil.getJcrContentOrSelf;
import static com.peregrine.replication.ReplicationUtil.markAsActivated;
import static com.peregrine.replication.ReplicationUtil.markAsDeactivated;
import static java.util.Objects.isNull;
import static java.util.Objects.requireNonNullElse;

/**
 * Replication that only records the replication status and writes nothing anywhere.
 *
 * Used when the site is served from the Published version labels (requests with x-per-version-label: Published): publishing then
 * consists of labelling the versions (done by the Replication Servlet) and marking the resources as activated,
 * which this service does. Resources are found the same way as the Local File System Replication finds them.
 */
@Component(
        configurationPolicy = ConfigurationPolicy.REQUIRE,
        service = Replication.class,
        immediate = true
)
@Designate(ocd = StatusOnlyReplicationService.Configuration.class, factory = true)
public class StatusOnlyReplicationService extends FileReplicationServiceBase {

    @ObjectClassDefinition(
            name = "Peregrine: Status Only Replication Service",
            description = "Marks resources as published without rendering or copying them (content is served from the Published label)"
    )
    @interface Configuration {

        @AttributeDefinition(
                name = "Name",
                description = "Name of the Replication Service",
                defaultValue = "cdn"
        )
        String name();

        @AttributeDefinition(
                name = "Description",
                description = "Description of this Replication Service"
        )
        String description() default "Marks resources as published; the CDN serves them from the Published label";

    }

    @Reference
    @SuppressWarnings("unused")
    private ReferenceLister referenceLister;

    @Reference
    @SuppressWarnings("unused")
    private RenderService renderService;

    @Activate
    @Modified
    @SuppressWarnings("unused")
    void configure(final Configuration configuration) {
        init(configuration.name(), configuration.description());
    }

    @Override
    public List<Resource> prepare(final Collection<Resource> resources) {
        // No renditions to create: only original files are served
        return filterReferences(new LinkedList<>(resources));
    }

    @Override
    public List<Resource> replicate(final Collection<Resource> resourceList) throws ReplicationException {
        final ResourceResolver resourceResolver = findResolver(resourceList);
        if (isNull(resourceResolver)) {
            return Collections.emptyList();
        }

        final List<Resource> answer = new LinkedList<>();
        for (final Resource item : filterReferences(new LinkedList<>(resourceList))) {
            final Resource contentResource = item.getChild(JCR_CONTENT);
            markAsActivated(requireNonNullElse(contentResource, item), item.getPath());
            answer.add(item);
        }

        try {
            final Session session = resourceResolver.adaptTo(Session.class);
            if (!isNull(session)) {
                session.save();
            }
        } catch (final RepositoryException e) {
            throw new ReplicationException("Failed to save the replication status", e);
        }

        return answer;
    }

    @Override
    RenderService getRenderService() {
        return renderService;
    }

    @Override
    ReferenceLister getReferenceLister() {
        return referenceLister;
    }

    @Override
    boolean isFolderOnTarget(final String path) {
        return true;
    }

    @Override
    File createTargetFolder(final String path) {
        return null;
    }

    @Override
    List<ExportExtension> getExportExtensions() {
        return Collections.emptyList();
    }

    @Override
    List<String> getMandatoryRenditions() {
        return Collections.emptyList();
    }

    @Override
    void removeReplica(final Resource resource, final Pattern namePattern, final boolean isFolder) {
        markAsDeactivated(getJcrContentOrSelf(resource));
    }

}
