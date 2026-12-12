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

import java.net.URI;
import java.util.HashMap;
import java.util.Map;

import static org.apache.commons.lang3.StringUtils.isBlank;

/**
 * Configuration of the {@link ConfluenceApiV2Mock}. The mock only accepts requests matching this configuration, i.e.
 * requests sent to the configured root url and authenticated with the configured credentials, and only knows the
 * configured space containing the configured ancestor page.
 * <p>
 * Values are taken from command line arguments ({@code --root-url=...}) and fall back to the environment variables
 * also used by the integration tests ({@code CPI_ROOT_URL}, ...), so that the mock and the integration tests can be
 * configured with the same environment.
 *
 * @author Christian Stettler
 */
public class ConfluenceApiV2MockConfiguration {

    private static final String DEFAULT_ROOT_URL = "http://localhost:8090/wiki";
    private static final String DEFAULT_SPACE_ID = "65537";
    private static final String DEFAULT_ANCESTOR_TITLE = "Ancestor";

    private final URI rootUrl;
    private final String username;
    private final String passwordOrPersonalAccessToken;
    private final String spaceKey;
    private final String spaceId;
    private final String ancestorId;
    private final String ancestorTitle;

    /**
     * @param rootUrl                       root url of the mocked Confluence (e.g. {@code http://localhost:8090/wiki}),
     *                                      defines the port the mock listens on and the context path it serves
     * @param username                      username expected for basic authentication, or {@code null} / empty if a
     *                                      bearer token is expected instead
     * @param passwordOrPersonalAccessToken password or api token (basic authentication) or personal access token (bearer
     *                                      authentication)
     * @param spaceKey                      key of the only space known to the mock
     * @param spaceId                       id of the only space known to the mock, or {@code null} for a default id
     * @param ancestorId                    id of the ancestor page initially present in the space
     * @param ancestorTitle                 title of the ancestor page, or {@code null} for a default title
     */
    public ConfluenceApiV2MockConfiguration(String rootUrl, String username, String passwordOrPersonalAccessToken, String spaceKey, String spaceId, String ancestorId, String ancestorTitle) {
        this.rootUrl = URI.create(mandatory(rootUrl, "root url").replaceAll("/+$", ""));
        this.username = username != null ? username : "";
        this.passwordOrPersonalAccessToken = mandatory(passwordOrPersonalAccessToken, "password or personal access token");
        this.spaceKey = mandatory(spaceKey, "space key");
        this.spaceId = isBlank(spaceId) ? DEFAULT_SPACE_ID : spaceId;
        this.ancestorId = mandatory(ancestorId, "ancestor id");
        this.ancestorTitle = isBlank(ancestorTitle) ? DEFAULT_ANCESTOR_TITLE : ancestorTitle;

        if (this.rootUrl.getHost() == null || !"http".equals(this.rootUrl.getScheme())) {
            throw new IllegalArgumentException("root url must be an absolute http url, but was '" + rootUrl + "'");
        }

        if (this.spaceId.equals(this.ancestorId)) {
            throw new IllegalArgumentException("space id and ancestor id must differ");
        }
    }

    /**
     * Creates the configuration from command line arguments ({@code --root-url}, {@code --username}, {@code --password},
     * {@code --space-key}, {@code --space-id}, {@code --ancestor-id}, {@code --ancestor-title}), falling back to the
     * environment variables {@code CPI_ROOT_URL}, {@code CPI_USERNAME}, {@code CPI_PASSWORD}, {@code CPI_SPACE_KEY},
     * {@code CPI_SPACE_ID}, {@code CPI_ANCESTOR_ID} and {@code CPI_ANCESTOR_TITLE}.
     *
     * @param args        command line arguments in the form {@code --name=value}
     * @param environment environment variables
     * @return the configuration
     */
    public static ConfluenceApiV2MockConfiguration fromArgumentsAndEnvironment(String[] args, Map<String, String> environment) {
        Map<String, String> arguments = new HashMap<>();
        for (String arg : args) {
            if (!arg.startsWith("--") || !arg.contains("=")) {
                throw new IllegalArgumentException("arguments must be passed as --name=value, but was '" + arg + "'");
            }

            arguments.put(arg.substring(2, arg.indexOf('=')), arg.substring(arg.indexOf('=') + 1));
        }

        return new ConfluenceApiV2MockConfiguration(
                value(arguments, "root-url", environment, "CPI_ROOT_URL", DEFAULT_ROOT_URL),
                value(arguments, "username", environment, "CPI_USERNAME", null),
                value(arguments, "password", environment, "CPI_PASSWORD", null),
                value(arguments, "space-key", environment, "CPI_SPACE_KEY", null),
                value(arguments, "space-id", environment, "CPI_SPACE_ID", null),
                value(arguments, "ancestor-id", environment, "CPI_ANCESTOR_ID", null),
                value(arguments, "ancestor-title", environment, "CPI_ANCESTOR_TITLE", null)
        );
    }

    public URI rootUrl() {
        return this.rootUrl;
    }

    public String host() {
        return this.rootUrl.getHost();
    }

    public int port() {
        return this.rootUrl.getPort() != -1 ? this.rootUrl.getPort() : 80;
    }

    /**
     * @return path of the root url without trailing slash (e.g. {@code /wiki}), or an empty string
     */
    public String contextPath() {
        return this.rootUrl.getPath() != null ? this.rootUrl.getPath() : "";
    }

    public String username() {
        return this.username;
    }

    public String passwordOrPersonalAccessToken() {
        return this.passwordOrPersonalAccessToken;
    }

    public String spaceKey() {
        return this.spaceKey;
    }

    public String spaceId() {
        return this.spaceId;
    }

    public String ancestorId() {
        return this.ancestorId;
    }

    public String ancestorTitle() {
        return this.ancestorTitle;
    }

    @Override
    public String toString() {
        return "root url: " + this.rootUrl
                + ", authentication: " + (this.username.isEmpty() ? "bearer token" : "basic (username '" + this.username + "')")
                + ", space key: " + this.spaceKey
                + ", space id: " + this.spaceId
                + ", ancestor id: " + this.ancestorId
                + ", ancestor title: " + this.ancestorTitle;
    }

    private static String value(Map<String, String> arguments, String argumentName, Map<String, String> environment, String environmentVariableName, String defaultValue) {
        if (arguments.containsKey(argumentName)) {
            return arguments.get(argumentName);
        }

        return environment.getOrDefault(environmentVariableName, defaultValue);
    }

    private static String mandatory(String value, String name) {
        if (isBlank(value)) {
            throw new IllegalArgumentException(name + " must be configured");
        }

        return value;
    }

}
