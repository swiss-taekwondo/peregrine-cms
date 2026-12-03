package com.peregrine.versions;

import com.google.common.collect.Iterators;
import com.peregrine.adaption.PerPageManager;
import com.peregrine.adaption.impl.PeregrineAdapterFactory;
import com.peregrine.commons.util.PerUtil;
import org.apache.sling.api.adapter.AdapterManager;
import org.apache.sling.api.resource.LoginException;
import org.apache.sling.api.resource.NonExistingResource;
import org.apache.sling.api.resource.PersistenceException;
import org.apache.sling.api.resource.Resource;
import org.apache.sling.api.resource.ResourceResolver;
import org.apache.sling.api.resource.ResourceUtil;
import org.apache.sling.api.resource.SyntheticResource;
import org.apache.sling.api.wrappers.ResourceResolverWrapper;
import org.apache.jackrabbit.JcrConstants;

import javax.jcr.Node;
import javax.jcr.RepositoryException;
import javax.jcr.Session;
import javax.jcr.version.Version;
import javax.jcr.version.VersionManager;
import javax.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

import static com.peregrine.commons.Strings.SLASH;
import static com.peregrine.commons.util.PerConstants.JCR_CONTENT;
import static java.util.Objects.isNull;
import static java.util.Objects.nonNull;
import static org.apache.commons.lang3.StringUtils.startsWith;
import static org.apache.commons.lang3.StringUtils.substringAfterLast;
import static org.apache.commons.lang3.StringUtils.substringBeforeLast;

public final class VersioningResourceResolver extends ResourceResolverWrapper {

    private static final String _JCR_CONTENT_ = SLASH + JCR_CONTENT + SLASH;

    private final List<String> exemptedPrimaryTypes = Arrays.asList(
            "nt:folder",
            "sling:Folder",
            "sling:OrderedFolder",
            "per:Site"
    );
    private final List<String> forcedPaths = Arrays.asList(
            "/content/"
    );
    private final List<String> exemptedPaths = Arrays.asList(
            "/content/admin",
            "/content/docs",
            "/content/apidocs"
    );

    private final ResourceResolver resolver;
    private final Function<String, Resource> versionProvider;

    public VersioningResourceResolver(final ResourceResolver resolver, final Function<String, Resource> versionProvider) {
        super(resolver);
        this.resolver = resolver;
        this.versionProvider = versionProvider;
    }

    public VersioningResourceResolver(final ResourceResolver resolver, final String versionLabel) {
        this(resolver, versionProvider(resolver, versionLabel));
    }

    private static Function<String, Resource> versionProvider(final ResourceResolver resolver, final String label) {
        final VersionManager versionManager = Optional.ofNullable(resolver.adaptTo(Session.class))
                .map(Session::getWorkspace)
                .map(w -> {
                    try {
                        return w.getVersionManager();
                    } catch (final RepositoryException e) {
                        return null;
                    }
                }).orElse(null);
        if (isNull(versionManager)) {
            return path -> null;
        }

        return path -> {
            try {
                final Version version = versionManager
                        .getVersionHistory(path)
                        .getVersionByLabel(label);
                if (nonNull(version)) {
                    final Node node = version.getFrozenNode();
                    final String versionPath = node.getPath();
                    return resolver.getResource(versionPath);
                }

            } catch (final RepositoryException e) {
                return null;
            }

            return null;
        };
    }

    @Override
    public Iterator<Resource> listChildren(final Resource parent) {
        final Resource wrappedResource = Optional.of(parent)
                .map(VersionedResource::unwrap)
                .map(r -> (Resource) r)
                .orElseGet(() -> wrap(parent));
        if (!(wrappedResource instanceof VersionedResource)) {
            return Iterators.transform(
                    resolver.listChildren(wrappedResource),
                    child -> new VersionedResource(this, child)
            );
        }

        final VersionedResource versionedResource = (VersionedResource) wrappedResource;
        final Resource parentVersion = versionedResource.getVersion();
        if (isNull(parentVersion)) {
            return wrap(resolver.listChildren(versionedResource.getResource()));
        }

        final String parentPath = parent.getPath();
        return Iterators.transform(
                resolver.listChildren(parentVersion),
                child -> new VersionedResource(this, parentPath, child)
        );
    }

    @Override
    public Resource getResource(final String path) {
        if (isNull(path)) {
            return null;
        }

        final Resource resource = resolver.getResource(path);
        if (nonNull(resource)) {
            return wrap(resource);
        }

        return getFromVersionOnly(path);
    }

    /**
     * A node deleted from the current content but still part of the labelled version, e.g. a component removed
     * from a page or a child removed from an object without publishing yet. Only works while the versioned node
     * itself (the page's jcr:content or the object) still exists.
     */
    private Resource getFromVersionOnly(final String path) {
        if (!isForcedPath(path)) {
            return null;
        }

        if (path.contains(_JCR_CONTENT_)) {
            final String contentPath = substringBeforeLast(path, _JCR_CONTENT_) + SLASH + JCR_CONTENT;
            final String relativePath = substringAfterLast(path, _JCR_CONTENT_);
            return Optional.ofNullable(resolver.getResource(contentPath))
                    .map(this::getVersionedNode)
                    .map(version -> version.getChild(relativePath))
                    .map(child -> (Resource) new VersionedResource(this, ResourceUtil.getParent(path), child))
                    .orElse(null);
        }

        String relativePath = ResourceUtil.getName(path);
        String ancestorPath = ResourceUtil.getParent(path);
        while (nonNull(ancestorPath) && isForcedPath(ancestorPath)) {
            final Resource ancestor = resolver.getResource(ancestorPath);
            if (nonNull(ancestor)) {
                if (!forceVersion(ancestor) || PerUtil.isJcrContent(ancestor) || !isNodeVersionable(ancestor)) {
                    return null;
                }

                final String childPath = relativePath;
                return Optional.ofNullable(getVersionedNode(ancestor))
                        .map(version -> version.getChild(childPath))
                        .map(child -> (Resource) new VersionedResource(this, ResourceUtil.getParent(path), child))
                        .orElse(null);
            }

            relativePath = ResourceUtil.getName(ancestorPath) + SLASH + relativePath;
            ancestorPath = ResourceUtil.getParent(ancestorPath);
        }

        return null;
    }

    private boolean isForcedPath(final String path) {
        if (OBJECT_DEFINITIONS.matcher(path).matches()
                || exemptedPaths.stream().anyMatch(p -> path.equals(p) || path.startsWith(p + SLASH))) {
            return false;
        }

        return forcedPaths.stream().anyMatch(path::startsWith);
    }

    public Resource wrap(final Resource resource) {
        if (isNull(resource) || resource instanceof VersionedResource) {
            return resource;
        }

        final ResourceResolver resourceResolver = resource.getResourceResolver();
        final String path = resource.getPath();
        if (ResourceUtil.isNonExistingResource(resource)) {
            return resourceResolver == this ? resource
                    : new NonExistingResource(this, path);
        }

        if (ResourceUtil.isSyntheticResource(resource)) {
            return resourceResolver == this ? resource
                    : new SyntheticResource(this, path, resource.getResourceType());
        }

        if (ResourceUtil.isStarResource(resource)) {
            return resourceResolver == this ? resource
                    : new VersionedResource(this, resource);
        }

        if (!forceVersion(resource)) {
            return new VersionedResource(this, resource);
        }

        if (PerUtil.isJcrContent(resource)) {
            final Resource versionedNode = getVersionedNode(resource);
            if (nonNull(versionedNode)) {
                return new VersionedResource(this, resource, versionedNode);
            }
        } else if (path.contains(_JCR_CONTENT_)) {
            final String ancestorPath = substringBeforeLast(path, _JCR_CONTENT_) + SLASH + JCR_CONTENT;
            final Resource versionedNode = Optional.ofNullable(getVersionedNode(ancestorPath))
                    .map(r -> r.getChild(substringAfterLast(path, _JCR_CONTENT_)))
                    .orElse(null);
            if (nonNull(versionedNode)) {
                return new VersionedResource(this, resource, versionedNode);
            }
        }

        final Resource content = resource.getChild(JCR_CONTENT);
        if (nonNull(content) && isVersioned(content)) {
            return new VersionedResource(this, resource);
        }

        // Nodes versioned as a whole rather than through a jcr:content child (e.g. per:Object)
        final Resource ownVersion = getNodeLevelVersion(resource);
        if (nonNull(ownVersion)) {
            return new VersionedResource(this, resource, ownVersion);
        }

        // Descendants of such a node are read from the node's version
        final Resource ancestorVersion = getVersionFromNodeLevelAncestor(resource);
        if (nonNull(ancestorVersion)) {
            return new VersionedResource(this, resource, ancestorVersion);
        }

        return null;
    }

    private static boolean isNodeVersionable(final Resource resource) {
        final String[] mixins = resource.getValueMap().get(JcrConstants.JCR_MIXINTYPES, String[].class);
        return nonNull(mixins) && Arrays.asList(mixins).contains(JcrConstants.MIX_VERSIONABLE);
    }

    private Resource getNodeLevelVersion(final Resource resource) {
        if (PerUtil.isJcrContent(resource) || !isNodeVersionable(resource)) {
            return null;
        }

        return getVersionedNode(resource);
    }

    private Resource getVersionFromNodeLevelAncestor(final Resource resource) {
        String relativePath = resource.getName();
        Resource ancestor = resource.getParent();
        while (nonNull(ancestor) && forceVersion(ancestor) && !PerUtil.isJcrContent(ancestor)) {
            if (isNodeVersionable(ancestor)) {
                final String childPath = relativePath;
                return Optional.ofNullable(getVersionedNode(ancestor))
                        .map(version -> version.getChild(childPath))
                        .orElse(null);
            }

            relativePath = ancestor.getName() + SLASH + relativePath;
            ancestor = ancestor.getParent();
        }

        return null;
    }

    private Iterator<Resource> wrap(final Iterator<Resource> iterator) {
        return Iterators.filter(Iterators.transform(iterator, this::wrap), Objects::nonNull);
    }

    /**
     * Object definitions (schemas and dialogs that tell how objects are edited and rendered) are configuration, not
     * content: they are never published, so every view reads them as they are.
     */
    private static final java.util.regex.Pattern OBJECT_DEFINITIONS = java.util.regex.Pattern.compile("^/content/[^/]+/object-definitions(/.*)?$");

    private boolean forceVersion(final Resource resource) {
        if (exemptedPrimaryTypes.stream()
                .map(resource::isResourceType)
                .anyMatch(x -> x)
        ) {
            return false;
        }

        final String path = resource.getPath();
        if (exemptedPaths.stream().anyMatch(path::equals) || OBJECT_DEFINITIONS.matcher(path).matches()) {
            return false;
        }

        if (exemptedPaths.stream()
                .map(p -> p + SLASH)
                .anyMatch(path::startsWith)
        ) {
            return false;
        }

        return forcedPaths.stream().anyMatch(path::startsWith);
    }

    private Resource getVersionedNode(final Resource resource) {
        return getVersionedNode(resource.getPath());
    }

    private Resource getVersionedNode(final String path) {
        return versionProvider.apply(path);
    }

    private boolean isVersioned(final Resource resource) {
        return nonNull(getVersionedNode(resource));
    }

    @Override
    public Resource getResource(final Resource base, final String path) {
        String fullPath = path;
        if (nonNull(base) && !startsWith(fullPath, SLASH)) {
            fullPath = base.getPath() + SLASH + fullPath;
        }

        return getResource(fullPath);
    }

    @Override
    public <AdapterType> AdapterType adaptTo(final Class<AdapterType> type) {
        if (type.isAssignableFrom(getClass())) {
            return type.cast(this);
        }

        // Adapt this resolver, not the one it wraps: the page manager then finds pages in the labelled version
        final AdapterManager adapterManager = VersionedAdapterManagerBinder.getAdapterManager();
        final AdapterType adapter = nonNull(adapterManager)
                ? adapterManager.getAdapter(this, type)
                : PerPageManager.class.equals(type) ? PeregrineAdapterFactory.adapt(this, type) : null;
        return nonNull(adapter) ? adapter : resolver.adaptTo(type);
    }

    @Override
    public Iterable<Resource> getChildren(final Resource parent) {
        return () -> listChildren(parent);
    }

    @Override
    public boolean hasChildren(final Resource resource) {
        return listChildren(resource).hasNext();
    }

    @Override
    public Resource getParent(final Resource child) {
        return Optional.of(child)
                .map(Resource::getPath)
                .map(ResourceUtil::getParent)
                .map(this::getResource)
                .orElse(null);
    }

    @Override
    public Resource resolve(final String absPath) {
        return resolve(null, absPath);
    }

    @Override
    public Resource resolve(final HttpServletRequest request) {
        return resolve(request, request.getPathInfo());
    }

    @Override
    public Resource resolve(final HttpServletRequest request, final String absPath) {
        final Resource resource = resolver.resolve(request, absPath);
        final Resource wrap = wrap(resource);
        return nonNull(wrap) ? wrap : new NonExistingResource(this, resource.getPath());
    }

    @Override
    public Iterator<Resource> findResources(final String query, final String language) {
        return wrap(resolver.findResources(query, language));
    }

    @Override
    public Iterator<Map<String, Object>> queryResources(final String query, final String language) {
        return Iterators.transform(findResources(query, language), Resource::getValueMap);
    }

    @Override
    public ResourceResolver clone(final Map<String, Object> authenticationInfo) throws LoginException {
        return new VersioningResourceResolver(super.clone(authenticationInfo), versionProvider);
    }

    @Override
    public Resource create(final Resource parent, final String name, final Map<String, Object> properties) throws PersistenceException {
        return wrap(resolver.create(parent, name, properties));
    }

    @Override
    public Resource copy(final String srcAbsPath, final String destAbsPath) throws PersistenceException {
        return wrap(resolver.copy(srcAbsPath, destAbsPath));
    }

    @Override
    public Resource move(final String srcAbsPath, final String destAbsPath) throws PersistenceException {
        return wrap(resolver.move(srcAbsPath, destAbsPath));
    }

}
