/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.sahli.asciidoc.confluence.publisher.client.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLConnection;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toList;
import static org.apache.commons.lang3.StringUtils.isBlank;

/**
 * In-memory mock of the parts of the Confluence REST API v2 (and the REST API v1 endpoints still used alongside it)
 * required by {@code ConfluenceRestV2Client} and by the integration tests, intended for running the integration tests
 * locally without a real Confluence instance.
 * <p>
 * The mock only accepts requests sent to the configured root url and authenticated with the configured credentials
 * (basic authentication if a username is configured, bearer authentication otherwise), and only knows the configured
 * space containing the configured ancestor page. Pages, attachments, properties and labels created via the API are
 * kept in memory and returned by subsequent requests. On every start (and on {@link #reset()}), the mock is
 * initialized with the configured space and ancestor page only.
 * <p>
 * Start it from the command line via {@link #main(String[])} or programmatically via {@link #start(ConfluenceApiV2MockConfiguration)}.
 *
 * @author Christian Stettler
 */
public class ConfluenceApiV2Mock implements AutoCloseable {

    private static final String API_V2 = "/api/v2";
    private static final String API_V1 = "/rest/api";
    private static final String DOWNLOAD = "/download/attachments";
    private static final String ID = "([^/]+)";

    private static final int DEFAULT_V2_LIMIT = 25;
    private static final int MAX_V2_LIMIT = 250;
    private static final int DEFAULT_V1_LIMIT = 25;
    private static final int INCLUDED_RESULTS_LIMIT = 50;

    private final ConfluenceApiV2MockConfiguration configuration;
    private final boolean logRequests;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final List<Route> routes = new ArrayList<>();
    private final HttpServer httpServer;
    private final ExecutorService executorService;

    private final Map<String, Page> pages = new LinkedHashMap<>();
    private final Map<String, Attachment> attachments = new LinkedHashMap<>();
    private long nextId;

    private ConfluenceApiV2Mock(ConfluenceApiV2MockConfiguration configuration, boolean logRequests) throws IOException {
        this.configuration = configuration;
        this.logRequests = logRequests;

        registerRoutes();
        reset();

        this.executorService = Executors.newFixedThreadPool(4);
        this.httpServer = HttpServer.create(new InetSocketAddress(configuration.host(), configuration.port()), 0);
        this.httpServer.createContext("/", this::handle);
        this.httpServer.setExecutor(this.executorService);
        this.httpServer.start();
    }

    /**
     * Starts the mock with the given configuration, logging every request to standard out.
     *
     * @param configuration configuration to start the mock with
     * @return the started mock
     * @throws IOException if the configured port cannot be bound
     */
    public static ConfluenceApiV2Mock start(ConfluenceApiV2MockConfiguration configuration) throws IOException {
        return start(configuration, true);
    }

    /**
     * Starts the mock with the given configuration.
     *
     * @param configuration configuration to start the mock with
     * @param logRequests   whether to log every request to standard out
     * @return the started mock
     * @throws IOException if the configured port cannot be bound
     */
    public static ConfluenceApiV2Mock start(ConfluenceApiV2MockConfiguration configuration, boolean logRequests) throws IOException {
        return new ConfluenceApiV2Mock(configuration, logRequests);
    }

    /**
     * Starts the mock configured via command line arguments and environment variables (see
     * {@link ConfluenceApiV2MockConfiguration#fromArgumentsAndEnvironment(String[], Map)}) and keeps it running until
     * the process is terminated.
     *
     * @param args command line arguments in the form {@code --name=value}
     * @throws IOException if the configured port cannot be bound
     */
    public static void main(String[] args) throws IOException {
        ConfluenceApiV2MockConfiguration configuration = ConfluenceApiV2MockConfiguration.fromArgumentsAndEnvironment(args, System.getenv());
        ConfluenceApiV2Mock mock = start(configuration);
        Runtime.getRuntime().addShutdownHook(new Thread(mock::close));

        System.out.println("Confluence API v2 mock started (" + configuration + ")");
    }

    /**
     * @return the root url the mock is reachable at (including the context path, e.g. {@code http://localhost:8090/wiki})
     */
    public String rootUrl() {
        return "http://" + this.configuration.host() + ":" + this.httpServer.getAddress().getPort() + this.configuration.contextPath();
    }

    /**
     * Removes all content created via the API and restores the initial state with the configured space and ancestor page only.
     */
    public synchronized void reset() {
        this.pages.clear();
        this.attachments.clear();
        this.nextId = 100000;

        Page ancestor = new Page(this.configuration.ancestorId(), this.configuration.ancestorTitle(), null, "", null);
        this.pages.put(ancestor.id, ancestor);
    }

    /**
     * Stops the mock. All content is lost.
     */
    @Override
    public void close() {
        this.httpServer.stop(0);
        this.executorService.shutdownNow();
    }

    private void registerRoutes() {
        String spaces = API_V2 + "/spaces";
        String page = API_V2 + "/pages/" + ID;
        String content = API_V1 + "/content/" + ID;

        route("GET", spaces, this::getSpaces);
        route("GET", spaces + "/" + ID + "/pages", this::getPagesInSpace);
        route("POST", API_V2 + "/pages", this::createPage);
        route("GET", page, this::getPage);
        route("PUT", page, this::updatePage);
        route("DELETE", page, this::deletePage);
        route("GET", page + "/direct-children", this::getDirectChildren);
        route("GET", page + "/attachments", this::getAttachments);
        route("GET", API_V2 + "/attachments/" + ID, this::getAttachment);
        route("DELETE", API_V2 + "/attachments/" + ID, this::deleteAttachment);
        route("GET", page + "/labels", this::getLabels);
        route("GET", page + "/properties", this::getProperties);
        route("POST", page + "/properties", this::createProperty);
        route("GET", page + "/properties/" + ID, this::getProperty);
        route("PUT", page + "/properties/" + ID, this::updateProperty);
        route("DELETE", page + "/properties/" + ID, this::deleteProperty);

        route("GET", API_V1 + "/content", this::v1GetContents);
        route("GET", content, this::v1GetContent);
        route("DELETE", content, this::v1DeleteContent);
        route("GET", content + "/child/page", this::v1GetChildPages);
        route("GET", content + "/child/attachment", this::v1GetAttachments);
        route("POST", content + "/child/attachment", this::v1AddAttachment);
        route("POST", content + "/child/attachment/" + ID + "/data", this::v1UpdateAttachmentData);
        route("GET", content + "/label", this::v1GetLabels);
        route("POST", content + "/label", this::v1AddLabels);
        route("DELETE", content + "/label", this::v1DeleteLabel);
        route("GET", content + "/property/" + ID, this::v1GetProperty);

        route("GET", DOWNLOAD + "/" + ID + "/" + ID, this::downloadAttachment);
    }

    private void route(String method, String pathPattern, BiFunction<Request, List<String>, Response> handler) {
        this.routes.add(new Route(method, Pattern.compile(pathPattern), handler));
    }

    // request handling

    private void handle(HttpExchange exchange) throws IOException {
        Response response;

        try {
            Request request = new Request(exchange, this.configuration.contextPath());
            response = dispatch(request);
        } catch (Exception e) {
            e.printStackTrace();
            response = new Response(500, "text/plain", ("internal mock error: " + e).getBytes(UTF_8));
        }

        if (this.logRequests) {
            System.out.println("[confluence-mock] " + exchange.getRequestMethod() + " " + exchange.getRequestURI() + " -> " + response.status);
        }

        exchange.getResponseHeaders().set("Content-Type", response.contentType);
        try (OutputStream outputStream = exchange.getResponseBody()) {
            if (response.body.length == 0) {
                exchange.sendResponseHeaders(response.status, -1);
            } else {
                exchange.sendResponseHeaders(response.status, response.body.length);
                outputStream.write(response.body);
            }
        }
    }

    private Response dispatch(Request request) {
        boolean v1 = request.path == null || !request.path.startsWith(API_V2);

        try {
            if (request.path == null) {
                throw new ApiException(404, "not found (mock only serves requests below context path '" + this.configuration.contextPath() + "')");
            }

            if (!isAuthenticated(request)) {
                throw new ApiException(401, "authentication failed (mock expects " + (this.configuration.username().isEmpty() ? "bearer token" : "basic authentication") + " with configured credentials)");
            }

            boolean pathMatched = false;
            for (Route route : this.routes) {
                Matcher matcher = route.pathPattern.matcher(request.path);
                if (matcher.matches()) {
                    pathMatched = true;

                    if (route.method.equals(request.method)) {
                        List<String> pathParameters = new ArrayList<>();
                        for (int i = 1; i <= matcher.groupCount(); i++) {
                            pathParameters.add(decodePathSegment(matcher.group(i)));
                        }

                        synchronized (this) {
                            return route.handler.apply(request, pathParameters);
                        }
                    }
                }
            }

            throw pathMatched ? new ApiException(405, "method not allowed") : new ApiException(404, "not found (endpoint not supported by mock)");
        } catch (ApiException e) {
            return v1 ? v1Error(e) : v2Error(e);
        }
    }

    private boolean isAuthenticated(Request request) {
        String expectedAuthorization = this.configuration.username().isEmpty()
                ? "Bearer " + this.configuration.passwordOrPersonalAccessToken()
                : "Basic " + Base64.getEncoder().encodeToString((this.configuration.username() + ":" + this.configuration.passwordOrPersonalAccessToken()).getBytes(UTF_8));

        return expectedAuthorization.equals(request.header("Authorization"));
    }

    // rest api v2

    private Response getSpaces(Request request, List<String> pathParameters) {
        List<JsonNode> spaces = new ArrayList<>();
        Optional<String> keys = request.parameter("keys");
        Optional<String> ids = request.parameter("ids");

        boolean keyMatches = !keys.isPresent() || asList(keys.get()).contains(this.configuration.spaceKey());
        boolean idMatches = !ids.isPresent() || asList(ids.get()).contains(this.configuration.spaceId());
        if (keyMatches && idMatches) {
            spaces.add(spaceV2());
        }

        return json(200, pagedV2(spaces, request));
    }

    private Response getPagesInSpace(Request request, List<String> pathParameters) {
        String spaceId = pathParameters.get(0);
        if (!spaceId.equals(this.configuration.spaceId())) {
            throw new ApiException(404, "space with id '" + spaceId + "' not found");
        }

        Optional<String> title = request.parameter("title");
        List<JsonNode> results = this.pages.values().stream()
                .filter((page) -> !title.isPresent() || page.title.equals(title.get()))
                .filter((page) -> request.parameter("status").map((status) -> asList(status).contains("current")).orElse(true))
                .map((page) -> pageV2(page, request.parameter("body-format").orElse(null), false, false))
                .collect(toList());

        return json(200, pagedV2(results, request));
    }

    private Response createPage(Request request, List<String> pathParameters) {
        JsonNode payload = request.jsonBody();

        String spaceId = payload.path("spaceId").asText(null);
        if (!this.configuration.spaceId().equals(spaceId)) {
            throw new ApiException(400, "space with id '" + spaceId + "' not found");
        }

        assertCurrentStatus(payload);
        String title = mandatoryText(payload, "title");
        assertTitleNotTaken(title, null);

        String parentId = payload.path("parentId").asText(null);
        if (parentId == null) {
            throw new ApiException(400, "mock requires a parent id (pages are only allowed below the ancestor page)");
        }
        if (!this.pages.containsKey(parentId)) {
            throw new ApiException(400, "parent page with id '" + parentId + "' not found");
        }

        Page page = new Page(nextId(), title, parentId, storageBody(payload), payload.path("version").path("message").asText(null));
        this.pages.put(page.id, page);

        return json(200, pageV2(page, "storage", false, false));
    }

    private Response getPage(Request request, List<String> pathParameters) {
        Page page = existingPage(pathParameters.get(0));

        return json(200, pageV2(page, request.parameter("body-format").orElse(null), request.booleanParameter("include-properties"), request.booleanParameter("include-labels")));
    }

    private Response updatePage(Request request, List<String> pathParameters) {
        Page page = existingPage(pathParameters.get(0));
        JsonNode payload = request.jsonBody();

        String id = payload.path("id").asText(null);
        if (id != null && !id.equals(page.id)) {
            throw new ApiException(400, "id in payload '" + id + "' does not match id in path '" + page.id + "'");
        }

        assertCurrentStatus(payload);
        String title = mandatoryText(payload, "title");
        assertTitleNotTaken(title, page.id);

        if (!payload.path("version").path("number").isInt()) {
            throw new ApiException(400, "version number is required");
        }
        int newVersion = payload.path("version").path("number").asInt();
        if (newVersion != page.version + 1) {
            throw new ApiException(409, "version must be incremented: current version is " + page.version + ", but new version is " + newVersion);
        }

        String parentId = payload.path("parentId").asText(null);
        if (parentId != null && !parentId.equals(page.parentId)) {
            if (!this.pages.containsKey(parentId)) {
                throw new ApiException(400, "parent page with id '" + parentId + "' not found");
            }
            if (isSameOrDescendant(parentId, page.id)) {
                throw new ApiException(400, "page cannot be moved below itself");
            }

            page.parentId = parentId;
        }

        page.title = title;
        page.body = storageBody(payload);
        page.version = newVersion;
        page.versionMessage = payload.path("version").path("message").asText(null);
        page.minorEdit = payload.path("version").path("minorEdit").asBoolean(payload.path("minorEdit").asBoolean(false));
        page.versionCreatedAt = now();

        return json(200, pageV2(page, "storage", false, false));
    }

    private Response deletePage(Request request, List<String> pathParameters) {
        removePage(existingPage(pathParameters.get(0)));

        return noContent();
    }

    private Response getDirectChildren(Request request, List<String> pathParameters) {
        Page parent = existingPage(pathParameters.get(0));

        List<JsonNode> children = new ArrayList<>();
        childrenOf(parent).forEach((child) -> {
            ObjectNode childNode = this.objectMapper.createObjectNode();
            childNode.put("id", child.id);
            childNode.put("status", "current");
            childNode.put("title", child.title);
            childNode.put("type", "page");
            childNode.put("spaceId", this.configuration.spaceId());
            childNode.put("childPosition", children.size());
            children.add(childNode);
        });

        return json(200, pagedV2(children, request));
    }

    private Response getAttachments(Request request, List<String> pathParameters) {
        Page page = existingPage(pathParameters.get(0));
        Optional<String> fileName = request.parameter("filename");

        List<JsonNode> results = attachmentsOf(page).stream()
                .filter((attachment) -> !fileName.isPresent() || attachment.title.equals(fileName.get()))
                .map(this::attachmentV2)
                .collect(toList());

        return json(200, pagedV2(results, request));
    }

    private Response getAttachment(Request request, List<String> pathParameters) {
        return json(200, attachmentV2(existingAttachment(pathParameters.get(0))));
    }

    private Response deleteAttachment(Request request, List<String> pathParameters) {
        this.attachments.remove(existingAttachment(pathParameters.get(0)).id);

        return noContent();
    }

    private Response getLabels(Request request, List<String> pathParameters) {
        Page page = existingPage(pathParameters.get(0));

        return json(200, pagedV2(page.labels.stream().map(this::labelNode).collect(toList()), request));
    }

    private Response getProperties(Request request, List<String> pathParameters) {
        Page page = existingPage(pathParameters.get(0));
        Optional<String> key = request.parameter("key");

        List<JsonNode> results = page.properties.values().stream()
                .filter((property) -> !key.isPresent() || property.key.equals(key.get()))
                .map(this::propertyV2)
                .collect(toList());

        return json(200, pagedV2(results, request));
    }

    private Response createProperty(Request request, List<String> pathParameters) {
        Page page = existingPage(pathParameters.get(0));
        JsonNode payload = request.jsonBody();

        String key = mandatoryText(payload, "key");
        if (page.properties.containsKey(key)) {
            throw new ApiException(400, "property with key '" + key + "' already exists");
        }

        Property property = new Property(nextId(), key, payload.path("value").deepCopy());
        page.properties.put(key, property);

        return json(200, propertyV2(property));
    }

    private Response getProperty(Request request, List<String> pathParameters) {
        return json(200, propertyV2(existingProperty(existingPage(pathParameters.get(0)), pathParameters.get(1))));
    }

    private Response updateProperty(Request request, List<String> pathParameters) {
        Page page = existingPage(pathParameters.get(0));
        Property property = existingProperty(page, pathParameters.get(1));
        JsonNode payload = request.jsonBody();

        String key = mandatoryText(payload, "key");
        if (!key.equals(property.key)) {
            throw new ApiException(400, "key in payload '" + key + "' does not match key of property '" + property.key + "'");
        }

        int newVersion = payload.path("version").path("number").asInt(-1);
        if (newVersion != property.version + 1) {
            throw new ApiException(409, "version must be incremented: current version is " + property.version + ", but new version is " + newVersion);
        }

        property.value = payload.path("value").deepCopy();
        property.version = newVersion;

        return json(200, propertyV2(property));
    }

    private Response deleteProperty(Request request, List<String> pathParameters) {
        Page page = existingPage(pathParameters.get(0));
        page.properties.remove(existingProperty(page, pathParameters.get(1)).key);

        return noContent();
    }

    // rest api v1

    private Response v1GetContents(Request request, List<String> pathParameters) {
        Optional<String> spaceKey = request.parameter("spaceKey");
        Optional<String> title = request.parameter("title");
        String type = request.parameter("type").orElse("page");

        List<JsonNode> results = new ArrayList<>();
        if ("page".equals(type) && (!spaceKey.isPresent() || spaceKey.get().equals(this.configuration.spaceKey()))) {
            this.pages.values().stream()
                    .filter((page) -> !title.isPresent() || page.title.equals(title.get()))
                    .forEach((page) -> results.add(pageV1(page, request)));
        }

        return json(200, pagedV1(results, request, DEFAULT_V1_LIMIT));
    }

    private Response v1GetContent(Request request, List<String> pathParameters) {
        String contentId = pathParameters.get(0);
        if (this.attachments.containsKey(contentId)) {
            return json(200, attachmentV1(this.attachments.get(contentId)));
        }

        return json(200, pageV1(existingPage(contentId), request));
    }

    private Response v1DeleteContent(Request request, List<String> pathParameters) {
        String contentId = pathParameters.get(0);
        if (this.attachments.remove(contentId) == null) {
            removePage(existingPage(contentId));
        }

        return noContent();
    }

    private Response v1GetChildPages(Request request, List<String> pathParameters) {
        Page parent = existingPage(pathParameters.get(0));

        return json(200, pagedV1(childrenOf(parent).stream().map((child) -> pageV1(child, request)).collect(toList()), request, DEFAULT_V1_LIMIT));
    }

    private Response v1GetAttachments(Request request, List<String> pathParameters) {
        Page page = existingPage(pathParameters.get(0));
        Optional<String> fileName = request.parameter("filename");

        List<JsonNode> results = attachmentsOf(page).stream()
                .filter((attachment) -> !fileName.isPresent() || attachment.title.equals(fileName.get()))
                .map(this::attachmentV1)
                .collect(toList());

        return json(200, pagedV1(results, request, DEFAULT_V1_LIMIT));
    }

    private Response v1AddAttachment(Request request, List<String> pathParameters) {
        Page page = existingPage(pathParameters.get(0));
        assertXsrfCheckDisabled(request);

        MultipartFile file = request.multipartFile();
        if (attachmentsOf(page).stream().anyMatch((attachment) -> attachment.title.equals(file.fileName))) {
            throw new ApiException(400, "Cannot add a new attachment with same file name as an existing attachment: " + file.fileName);
        }

        Attachment attachment = new Attachment("att" + nextId(), page.id, file.fileName, file.contentType, file.content);
        this.attachments.put(attachment.id, attachment);

        ArrayNode results = this.objectMapper.createArrayNode().add(attachmentV1(attachment));
        ObjectNode response = this.objectMapper.createObjectNode();
        response.set("results", results);
        response.put("size", results.size());

        return json(200, response);
    }

    private Response v1UpdateAttachmentData(Request request, List<String> pathParameters) {
        Page page = existingPage(pathParameters.get(0));
        Attachment attachment = existingAttachment(pathParameters.get(1));
        if (!attachment.pageId.equals(page.id)) {
            throw new ApiException(404, "attachment with id '" + attachment.id + "' not found on page with id '" + page.id + "'");
        }
        assertXsrfCheckDisabled(request);

        MultipartFile file = request.multipartFile();
        if (!file.fileName.equals(attachment.title) && attachmentsOf(page).stream().anyMatch((existing) -> existing.title.equals(file.fileName))) {
            throw new ApiException(400, "Cannot rename attachment to the file name of an existing attachment: " + file.fileName);
        }

        attachment.title = file.fileName;
        attachment.mediaType = file.contentType;
        attachment.content = file.content;
        attachment.version++;

        return json(200, attachmentV1(attachment));
    }

    private Response v1GetLabels(Request request, List<String> pathParameters) {
        Page page = existingPage(pathParameters.get(0));

        return json(200, pagedV1(page.labels.stream().map(this::labelNode).collect(toList()), request, 200));
    }

    private Response v1AddLabels(Request request, List<String> pathParameters) {
        Page page = existingPage(pathParameters.get(0));
        JsonNode payload = request.jsonBody();

        List<JsonNode> labelNodes = new ArrayList<>();
        if (payload.isArray()) {
            payload.forEach(labelNodes::add);
        } else {
            labelNodes.add(payload);
        }

        for (JsonNode labelNode : labelNodes) {
            String name = mandatoryText(labelNode, "name").toLowerCase(Locale.ROOT);
            if (name.contains(" ")) {
                throw new ApiException(400, "label '" + name + "' must not contain spaces");
            }

            if (page.labels.stream().noneMatch((label) -> label.name.equals(name))) {
                page.labels.add(new Label(nextId(), name));
            }
        }

        return v1GetLabels(request, pathParameters);
    }

    private Response v1DeleteLabel(Request request, List<String> pathParameters) {
        Page page = existingPage(pathParameters.get(0));
        String name = request.parameter("name").orElseThrow(() -> new ApiException(400, "label name is required"));

        if (!page.labels.removeIf((label) -> label.name.equals(name))) {
            throw new ApiException(404, "label '" + name + "' not found on page with id '" + page.id + "'");
        }

        return noContent();
    }

    private Response v1GetProperty(Request request, List<String> pathParameters) {
        Page page = existingPage(pathParameters.get(0));
        Property property = Optional.ofNullable(page.properties.get(pathParameters.get(1)))
                .orElseThrow(() -> new ApiException(404, "property with key '" + pathParameters.get(1) + "' not found"));

        ObjectNode propertyNode = this.objectMapper.createObjectNode();
        propertyNode.put("id", property.id);
        propertyNode.put("key", property.key);
        propertyNode.set("value", property.value);
        propertyNode.set("version", this.objectMapper.createObjectNode().put("number", property.version));

        return json(200, propertyNode);
    }

    private Response downloadAttachment(Request request, List<String> pathParameters) {
        Page page = existingPage(pathParameters.get(0));
        Attachment attachment = attachmentsOf(page).stream()
                .filter((candidate) -> candidate.title.equals(pathParameters.get(1)))
                .findFirst()
                .orElseThrow(() -> new ApiException(404, "attachment '" + pathParameters.get(1) + "' not found on page with id '" + page.id + "'"));

        return new Response(200, attachment.mediaType, attachment.content);
    }

    // state

    private Page existingPage(String pageId) {
        return Optional.ofNullable(this.pages.get(pageId)).orElseThrow(() -> new ApiException(404, "page with id '" + pageId + "' not found"));
    }

    private Attachment existingAttachment(String attachmentId) {
        return Optional.ofNullable(this.attachments.get(attachmentId)).orElseThrow(() -> new ApiException(404, "attachment with id '" + attachmentId + "' not found"));
    }

    private static Property existingProperty(Page page, String propertyId) {
        return page.properties.values().stream()
                .filter((property) -> property.id.equals(propertyId))
                .findFirst()
                .orElseThrow(() -> new ApiException(404, "property with id '" + propertyId + "' not found on page with id '" + page.id + "'"));
    }

    private List<Page> childrenOf(Page parent) {
        return this.pages.values().stream().filter((page) -> parent.id.equals(page.parentId)).collect(toList());
    }

    private List<Attachment> attachmentsOf(Page page) {
        return this.attachments.values().stream().filter((attachment) -> attachment.pageId.equals(page.id)).collect(toList());
    }

    // like confluence, deleting a page moves its child pages to the parent of the deleted page
    private void removePage(Page page) {
        childrenOf(page).forEach((child) -> child.parentId = page.parentId);
        this.attachments.values().removeIf((attachment) -> attachment.pageId.equals(page.id));
        this.pages.remove(page.id);
    }

    private boolean isSameOrDescendant(String candidateId, String pageId) {
        for (Page candidate = this.pages.get(candidateId); candidate != null; candidate = candidate.parentId != null ? this.pages.get(candidate.parentId) : null) {
            if (candidate.id.equals(pageId)) {
                return true;
            }
        }

        return false;
    }

    private void assertTitleNotTaken(String title, String ownPageId) {
        boolean titleTaken = this.pages.values().stream().anyMatch((page) -> page.title.equals(title) && !page.id.equals(ownPageId));
        if (titleTaken) {
            throw new ApiException(400, "A page with this title already exists: A page already exists with the same TITLE in this space");
        }
    }

    private String nextId() {
        String id;
        do {
            id = String.valueOf(this.nextId++);
        } while (id.equals(this.configuration.ancestorId()) || id.equals(this.configuration.spaceId()));

        return id;
    }

    // payloads

    private static void assertCurrentStatus(JsonNode payload) {
        String status = payload.path("status").asText("current");
        if (!"current".equals(status)) {
            throw new ApiException(400, "mock only supports status 'current', but was '" + status + "'");
        }
    }

    private static void assertXsrfCheckDisabled(Request request) {
        if (!"no-check".equals(request.header("X-Atlassian-Token"))) {
            throw new ApiException(403, "XSRF check failed (header 'X-Atlassian-Token: no-check' missing)");
        }
    }

    private static String storageBody(JsonNode payload) {
        JsonNode body = payload.path("body");
        String representation = body.path("representation").asText(null);
        if (!"storage".equals(representation)) {
            throw new ApiException(400, "mock only supports body representation 'storage', but was '" + representation + "'");
        }

        if (!body.path("value").isTextual()) {
            throw new ApiException(400, "body value is required");
        }

        return body.path("value").asText();
    }

    private static String mandatoryText(JsonNode payload, String fieldName) {
        String value = payload.path(fieldName).asText(null);
        if (isBlank(value)) {
            throw new ApiException(400, fieldName + " is required");
        }

        return value;
    }

    private ObjectNode spaceV2() {
        ObjectNode spaceNode = this.objectMapper.createObjectNode();
        spaceNode.put("id", this.configuration.spaceId());
        spaceNode.put("key", this.configuration.spaceKey());
        spaceNode.put("name", this.configuration.spaceKey());
        spaceNode.put("type", "global");
        spaceNode.put("status", "current");
        spaceNode.put("homepageId", this.configuration.ancestorId());
        spaceNode.set("_links", this.objectMapper.createObjectNode().put("webui", "/spaces/" + this.configuration.spaceKey()));

        return spaceNode;
    }

    private ObjectNode pageV2(Page page, String bodyFormat, boolean includeProperties, boolean includeLabels) {
        ObjectNode pageNode = this.objectMapper.createObjectNode();
        pageNode.put("id", page.id);
        pageNode.put("status", "current");
        pageNode.put("title", page.title);
        pageNode.put("spaceId", this.configuration.spaceId());
        if (page.parentId != null) {
            pageNode.put("parentId", page.parentId);
            pageNode.put("parentType", "page");
        }
        pageNode.put("authorId", "mock-user");
        pageNode.put("createdAt", page.createdAt);
        pageNode.set("version", versionNode(page.version, page.versionMessage, page.minorEdit, page.versionCreatedAt));

        ObjectNode bodyNode = pageNode.putObject("body");
        if ("storage".equals(bodyFormat)) {
            bodyNode.putObject("storage").put("representation", "storage").put("value", page.body);
        }

        if (includeProperties) {
            pageNode.set("properties", includedResults(page.properties.values().stream().map(this::propertyV2).collect(toList())));
        }

        if (includeLabels) {
            pageNode.set("labels", includedResults(page.labels.stream().map(this::labelNode).collect(toList())));
        }

        ObjectNode linksNode = pageNode.putObject("_links");
        linksNode.put("webui", "/spaces/" + this.configuration.spaceKey() + "/pages/" + page.id);
        linksNode.put("base", rootUrl());

        return pageNode;
    }

    private ObjectNode pageV1(Page page, Request request) {
        ObjectNode pageNode = this.objectMapper.createObjectNode();
        pageNode.put("id", page.id);
        pageNode.put("type", "page");
        pageNode.put("status", "current");
        pageNode.put("title", page.title);
        pageNode.set("space", this.objectMapper.createObjectNode().put("id", this.configuration.spaceId()).put("key", this.configuration.spaceKey()));

        ObjectNode versionNode = pageNode.putObject("version");
        versionNode.put("number", page.version);
        versionNode.put("when", page.versionCreatedAt);
        versionNode.put("message", page.versionMessage != null ? page.versionMessage : "");
        versionNode.put("minorEdit", page.minorEdit);

        if (request.parameter("expand").map((expand) -> asList(expand).contains("body.storage")).orElse(false)) {
            pageNode.putObject("body").putObject("storage").put("value", page.body).put("representation", "storage");
        }

        if (page.parentId != null) {
            pageNode.putArray("ancestors").addObject().put("id", page.parentId).put("type", "page");
        }

        pageNode.putObject("_links").put("webui", "/spaces/" + this.configuration.spaceKey() + "/pages/" + page.id);

        return pageNode;
    }

    private ObjectNode attachmentV2(Attachment attachment) {
        ObjectNode attachmentNode = this.objectMapper.createObjectNode();
        attachmentNode.put("id", attachment.id);
        attachmentNode.put("status", "current");
        attachmentNode.put("title", attachment.title);
        attachmentNode.put("createdAt", attachment.createdAt);
        attachmentNode.put("pageId", attachment.pageId);
        attachmentNode.put("mediaType", attachment.mediaType);
        attachmentNode.put("fileSize", attachment.content.length);
        attachmentNode.put("downloadLink", downloadLink(attachment));
        attachmentNode.set("version", versionNode(attachment.version, null, false, attachment.createdAt));

        ObjectNode linksNode = attachmentNode.putObject("_links");
        linksNode.put("download", downloadLink(attachment));
        linksNode.put("webui", "/pages/viewpageattachments.action?pageId=" + attachment.pageId);

        return attachmentNode;
    }

    private ObjectNode attachmentV1(Attachment attachment) {
        ObjectNode attachmentNode = this.objectMapper.createObjectNode();
        attachmentNode.put("id", attachment.id);
        attachmentNode.put("type", "attachment");
        attachmentNode.put("status", "current");
        attachmentNode.put("title", attachment.title);
        attachmentNode.set("version", this.objectMapper.createObjectNode().put("number", attachment.version));
        attachmentNode.set("container", this.objectMapper.createObjectNode().put("id", attachment.pageId).put("type", "page"));
        attachmentNode.set("metadata", this.objectMapper.createObjectNode().put("mediaType", attachment.mediaType));
        attachmentNode.set("extensions", this.objectMapper.createObjectNode().put("mediaType", attachment.mediaType).put("fileSize", attachment.content.length));
        attachmentNode.set("_links", this.objectMapper.createObjectNode().put("download", downloadLink(attachment)));

        return attachmentNode;
    }

    private String downloadLink(Attachment attachment) {
        return DOWNLOAD + "/" + attachment.pageId + "/" + encodePathSegment(attachment.title) + "?version=" + attachment.version + "&api=v2";
    }

    private ObjectNode propertyV2(Property property) {
        ObjectNode propertyNode = this.objectMapper.createObjectNode();
        propertyNode.put("id", property.id);
        propertyNode.put("key", property.key);
        propertyNode.set("value", property.value);
        propertyNode.set("version", versionNode(property.version, "", false, now()));

        return propertyNode;
    }

    private ObjectNode labelNode(Label label) {
        return this.objectMapper.createObjectNode().put("id", label.id).put("name", label.name).put("prefix", "global");
    }

    private ObjectNode versionNode(int number, String message, boolean minorEdit, String createdAt) {
        ObjectNode versionNode = this.objectMapper.createObjectNode();
        versionNode.put("number", number);
        versionNode.put("message", message != null ? message : "");
        versionNode.put("minorEdit", minorEdit);
        versionNode.put("authorId", "mock-user");
        versionNode.put("createdAt", createdAt);

        return versionNode;
    }

    // like confluence, included results (e.g. via include-properties) are limited in size
    private ObjectNode includedResults(List<JsonNode> results) {
        ObjectNode includedNode = this.objectMapper.createObjectNode();
        includedNode.putArray("results").addAll(results.subList(0, Math.min(results.size(), INCLUDED_RESULTS_LIMIT)));
        includedNode.putObject("meta").put("hasMore", results.size() > INCLUDED_RESULTS_LIMIT);

        return includedNode;
    }

    private ObjectNode pagedV2(List<JsonNode> results, Request request) {
        int limit = Math.min(Math.max(request.intParameter("limit", DEFAULT_V2_LIMIT), 1), MAX_V2_LIMIT);
        int offset = request.parameter("cursor").map(ConfluenceApiV2Mock::decodeCursor).orElse(0);
        int end = Math.min(offset + limit, results.size());

        ObjectNode responseNode = this.objectMapper.createObjectNode();
        responseNode.putArray("results").addAll(results.subList(Math.min(offset, end), end));

        ObjectNode linksNode = responseNode.putObject("_links");
        if (end < results.size()) {
            linksNode.put("next", this.configuration.contextPath() + request.pathWithQueryWithout("cursor") + "cursor=" + encodeCursor(end));
        }
        linksNode.put("base", rootUrl());

        return responseNode;
    }

    private ObjectNode pagedV1(List<JsonNode> results, Request request, int defaultLimit) {
        int limit = Math.max(request.intParameter("limit", defaultLimit), 1);
        int start = Math.max(request.intParameter("start", 0), 0);
        int end = Math.min(start + limit, results.size());

        ObjectNode responseNode = this.objectMapper.createObjectNode();
        ArrayNode resultsNode = responseNode.putArray("results").addAll(results.subList(Math.min(start, end), end));
        responseNode.put("start", start);
        responseNode.put("limit", limit);
        responseNode.put("size", resultsNode.size());

        ObjectNode linksNode = responseNode.putObject("_links");
        if (end < results.size()) {
            linksNode.put("next", request.pathWithQueryWithout("start") + "start=" + end);
        }
        linksNode.put("base", rootUrl());
        linksNode.put("context", this.configuration.contextPath());

        return responseNode;
    }

    private Response json(int status, JsonNode body) {
        try {
            return new Response(status, "application/json;charset=UTF-8", this.objectMapper.writeValueAsBytes(body));
        } catch (IOException e) {
            throw new IllegalStateException("could not serialize response", e);
        }
    }

    private static Response noContent() {
        return new Response(204, "application/json;charset=UTF-8", new byte[0]);
    }

    private Response v2Error(ApiException e) {
        ObjectNode errorNode = this.objectMapper.createObjectNode();
        errorNode.putArray("errors").addObject()
                .put("status", e.status)
                .put("code", reasonFor(e.status).toUpperCase(Locale.ROOT).replace(' ', '_'))
                .put("title", reasonFor(e.status))
                .put("detail", e.getMessage());

        return json(e.status, errorNode);
    }

    private Response v1Error(ApiException e) {
        ObjectNode errorNode = this.objectMapper.createObjectNode();
        errorNode.put("statusCode", e.status);
        errorNode.put("message", e.getMessage());
        errorNode.put("reason", reasonFor(e.status));

        return json(e.status, errorNode);
    }

    private static String reasonFor(int status) {
        switch (status) {
            case 400:
                return "Bad Request";
            case 401:
                return "Unauthorized";
            case 403:
                return "Forbidden";
            case 404:
                return "Not Found";
            case 405:
                return "Method Not Allowed";
            case 409:
                return "Conflict";
            case 415:
                return "Unsupported Media Type";
            default:
                return "Error";
        }
    }

    // utilities

    private static String now() {
        return Instant.now().toString();
    }

    private static List<String> asList(String commaSeparatedValues) {
        List<String> values = new ArrayList<>();
        for (String value : commaSeparatedValues.split(",")) {
            values.add(value.trim());
        }

        return values;
    }

    private static String encodeCursor(int offset) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(("offset:" + offset).getBytes(UTF_8));
    }

    private static int decodeCursor(String cursor) {
        try {
            String decodedCursor = new String(Base64.getUrlDecoder().decode(cursor), UTF_8);

            return Integer.parseInt(decodedCursor.substring("offset:".length()));
        } catch (RuntimeException e) {
            throw new ApiException(400, "invalid cursor '" + cursor + "'");
        }
    }

    private static String encodePathSegment(String value) {
        return URLEncoder.encode(value, UTF_8).replace("+", "%20");
    }

    private static String decodePathSegment(String value) {
        return URLDecoder.decode(value.replace("+", "%2B"), UTF_8);
    }

    // model

    private static class Page {

        final String id;
        final String createdAt = now();
        final Map<String, Property> properties = new LinkedHashMap<>();
        final List<Label> labels = new ArrayList<>();
        String title;
        String parentId;
        String body;
        int version = 1;
        String versionMessage;
        boolean minorEdit;
        String versionCreatedAt = this.createdAt;

        Page(String id, String title, String parentId, String body, String versionMessage) {
            this.id = id;
            this.title = title;
            this.parentId = parentId;
            this.body = body;
            this.versionMessage = versionMessage;
        }

    }

    private static class Attachment {

        final String id;
        final String pageId;
        final String createdAt = now();
        String title;
        String mediaType;
        byte[] content;
        int version = 1;

        Attachment(String id, String pageId, String title, String mediaType, byte[] content) {
            this.id = id;
            this.pageId = pageId;
            this.title = title;
            this.mediaType = mediaType;
            this.content = content;
        }

    }

    private static class Property {

        final String id;
        final String key;
        JsonNode value;
        int version = 1;

        Property(String id, String key, JsonNode value) {
            this.id = id;
            this.key = key;
            this.value = value;
        }

    }

    private static class Label {

        final String id;
        final String name;

        Label(String id, String name) {
            this.id = id;
            this.name = name;
        }

    }

    // http

    private static class Route {

        final String method;
        final Pattern pathPattern;
        final BiFunction<Request, List<String>, Response> handler;

        Route(String method, Pattern pathPattern, BiFunction<Request, List<String>, Response> handler) {
            this.method = method;
            this.pathPattern = pathPattern;
            this.handler = handler;
        }

    }

    private static class Request {

        private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

        final String method;
        final String path;
        final List<String> rawQueryParameters = new ArrayList<>();
        final Map<String, String> parameters = new LinkedHashMap<>();
        final HttpExchange exchange;
        final byte[] body;

        Request(HttpExchange exchange, String contextPath) throws IOException {
            this.exchange = exchange;
            this.method = exchange.getRequestMethod();

            String rawPath = exchange.getRequestURI().getRawPath();
            this.path = rawPath.startsWith(contextPath + "/") ? rawPath.substring(contextPath.length()) : null;

            String rawQuery = exchange.getRequestURI().getRawQuery();
            if (rawQuery != null) {
                for (String rawQueryParameter : rawQuery.split("&")) {
                    if (rawQueryParameter.isEmpty()) {
                        continue;
                    }

                    this.rawQueryParameters.add(rawQueryParameter);
                    String[] nameAndValue = rawQueryParameter.split("=", 2);
                    this.parameters.putIfAbsent(URLDecoder.decode(nameAndValue[0], UTF_8), nameAndValue.length > 1 ? URLDecoder.decode(nameAndValue[1], UTF_8) : "");
                }
            }

            try (InputStream inputStream = exchange.getRequestBody()) {
                this.body = inputStream.readAllBytes();
            }
        }

        String header(String name) {
            return this.exchange.getRequestHeaders().getFirst(name);
        }

        Optional<String> parameter(String name) {
            return Optional.ofNullable(this.parameters.get(name));
        }

        boolean booleanParameter(String name) {
            return parameter(name).map(Boolean::parseBoolean).orElse(false);
        }

        int intParameter(String name, int defaultValue) {
            try {
                return parameter(name).map(Integer::parseInt).orElse(defaultValue);
            } catch (NumberFormatException e) {
                throw new ApiException(400, "parameter '" + name + "' must be a number");
            }
        }

        // path (without context path) and query without the given parameter, ready for appending a parameter
        String pathWithQueryWithout(String parameterName) {
            String query = this.rawQueryParameters.stream()
                    .filter((rawQueryParameter) -> !rawQueryParameter.startsWith(parameterName + "="))
                    .collect(joining("&"));

            return this.path + "?" + (query.isEmpty() ? "" : query + "&");
        }

        JsonNode jsonBody() {
            String contentType = header("Content-Type");
            if (contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith("application/json")) {
                throw new ApiException(415, "content type 'application/json' expected, but was '" + contentType + "'");
            }

            try {
                return OBJECT_MAPPER.readTree(this.body);
            } catch (IOException e) {
                throw new ApiException(400, "invalid json payload: " + e.getMessage());
            }
        }

        MultipartFile multipartFile() {
            String contentType = header("Content-Type");
            Matcher boundaryMatcher = Pattern.compile("boundary=\"?([^\";]+)\"?").matcher(contentType != null ? contentType : "");
            if (contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith("multipart/form-data") || !boundaryMatcher.find()) {
                throw new ApiException(415, "content type 'multipart/form-data' expected, but was '" + contentType + "'");
            }

            byte[] delimiter = ("--" + boundaryMatcher.group(1)).getBytes(UTF_8);
            int partStart = indexOf(this.body, delimiter, 0);
            while (partStart != -1) {
                int headersStart = partStart + delimiter.length + 2;
                int nextDelimiter = indexOf(this.body, delimiter, headersStart);
                if (nextDelimiter == -1) {
                    break;
                }

                int headersEnd = indexOf(this.body, "\r\n\r\n".getBytes(UTF_8), headersStart);
                if (headersEnd != -1 && headersEnd < nextDelimiter) {
                    String headers = new String(this.body, headersStart, headersEnd - headersStart, UTF_8);
                    Optional<String> fileName = fileNameFrom(headers);
                    if (headers.matches("(?is).*content-disposition:[^\\r\\n]*name=\"file\".*") && fileName.isPresent()) {
                        byte[] content = new byte[nextDelimiter - 2 - (headersEnd + 4)];
                        System.arraycopy(this.body, headersEnd + 4, content, 0, content.length);

                        return new MultipartFile(fileName.get(), contentTypeFrom(headers, fileName.get()), content);
                    }
                }

                partStart = nextDelimiter;
            }

            throw new ApiException(400, "multipart part 'file' with file name expected");
        }

        private static Optional<String> fileNameFrom(String headers) {
            Matcher extendedFileNameMatcher = Pattern.compile("filename\\*=(?:UTF-8|utf-8)''([^;\\r\\n]+)").matcher(headers);
            if (extendedFileNameMatcher.find()) {
                return Optional.of(URLDecoder.decode(extendedFileNameMatcher.group(1).replace("+", "%2B"), UTF_8));
            }

            Matcher fileNameMatcher = Pattern.compile("filename=\"([^\"]*)\"").matcher(headers);

            return fileNameMatcher.find() && !fileNameMatcher.group(1).isEmpty() ? Optional.of(fileNameMatcher.group(1)) : Optional.empty();
        }

        private static String contentTypeFrom(String headers, String fileName) {
            Matcher contentTypeMatcher = Pattern.compile("(?i)content-type:\\s*([^\\r\\n;]+)").matcher(headers);
            String contentType = contentTypeMatcher.find() ? contentTypeMatcher.group(1).trim() : "application/octet-stream";

            if ("application/octet-stream".equals(contentType)) {
                String guessedContentType = URLConnection.guessContentTypeFromName(fileName);

                return guessedContentType != null ? guessedContentType : contentType;
            }

            return contentType;
        }

        private static int indexOf(byte[] data, byte[] pattern, int fromIndex) {
            outer:
            for (int i = Math.max(fromIndex, 0); i <= data.length - pattern.length; i++) {
                for (int j = 0; j < pattern.length; j++) {
                    if (data[i + j] != pattern[j]) {
                        continue outer;
                    }
                }

                return i;
            }

            return -1;
        }

    }

    private static class MultipartFile {

        final String fileName;
        final String contentType;
        final byte[] content;

        MultipartFile(String fileName, String contentType, byte[] content) {
            this.fileName = fileName;
            this.contentType = contentType;
            this.content = content;
        }

    }

    private static class Response {

        final int status;
        final String contentType;
        final byte[] body;

        Response(int status, String contentType, byte[] body) {
            this.status = status;
            this.contentType = contentType;
            this.body = body;
        }

    }

    private static class ApiException extends RuntimeException {

        final int status;

        ApiException(int status, String message) {
            super(message);
            this.status = status;
        }

    }

}
