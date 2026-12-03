/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.hop.ui.hopgui.security;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.apache.hop.core.json.HopJson;
import org.apache.hop.core.security.CrossSitePolicy;
import org.apache.hop.core.security.HopSecurityConfig;
import org.apache.hop.core.security.HopSecurityContext;
import org.apache.hop.core.security.HopSecurityContextResolver;
import org.apache.hop.core.security.HopUser;
import org.apache.hop.core.security.HopUserStore;
import org.apache.hop.core.security.Permission;
import org.apache.hop.core.security.repository.AppDbException;
import org.apache.hop.core.security.repository.DuplicateUserException;

/**
 * Admin-only REST endpoint ({@code POST /api/auth/register}) for creating standard {@code USER}
 * accounts via {@link HopUserStore#registerUser(String, String)}.
 */
public class HopUserRegistrationServlet extends HttpServlet {

  private static final long serialVersionUID = 1L;
  private static final Logger LOG = Logger.getLogger(HopUserRegistrationServlet.class.getName());

  static final int MAX_REQUEST_BODY_BYTES = 4096;
  static final String FIELD_USERNAME = "username";
  static final String FIELD_PASSWORD = "password";

  private static final ObjectMapper STRICT_OBJECT_MAPPER = createStrictObjectMapper();

  private final transient Supplier<HopSecurityConfig> configSupplier;
  private final transient Supplier<HopUserStore> userStoreSupplier;

  public HopUserRegistrationServlet() {
    this(HopSecurityConfig::load, HopUserStore::getInstance);
  }

  HopUserRegistrationServlet(
      Supplier<HopSecurityConfig> configSupplier, Supplier<HopUserStore> userStoreSupplier) {
    this.configSupplier = Objects.requireNonNull(configSupplier, "configSupplier");
    this.userStoreSupplier = Objects.requireNonNull(userStoreSupplier, "userStoreSupplier");
  }

  @Override
  protected void service(HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    if (!"POST".equalsIgnoreCase(request.getMethod())) {
      response.setHeader("Allow", "POST");
      writeError(response, HttpServletResponse.SC_METHOD_NOT_ALLOWED, "Method not allowed.");
      return;
    }
    doPost(request, response);
  }

  @Override
  protected void doPost(HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    HopSecurityConfig config = configSupplier.get();
    if (config == null) {
      writeError(response, HttpServletResponse.SC_FORBIDDEN, "User registration is disabled.");
      return;
    }

    if (!isCrossSiteAllowed(request, config.resolveCrossSitePolicy())) {
      writeError(
          response, HttpServletResponse.SC_FORBIDDEN, "Cross-site requests are not allowed.");
      return;
    }

    if (config.getAuthMode() != HopSecurityConfig.AuthMode.BASIC) {
      writeError(
          response,
          HttpServletResponse.SC_FORBIDDEN,
          "User registration is only supported in BASIC authentication mode.");
      return;
    }

    HopSecurityContext context = authenticateAndResolveContext(request, response, config);
    if (context == null) {
      return;
    }

    if (config.resolveRegistrationPolicy() != HopSecurityConfig.RegistrationPolicy.ADMIN_ONLY) {
      writeError(response, HttpServletResponse.SC_FORBIDDEN, "User registration is disabled.");
      return;
    }

    if (!context.allows(Permission.SECURITY_MANAGE)) {
      writeError(
          response, HttpServletResponse.SC_FORBIDDEN, "Administrator privileges are required.");
      return;
    }

    if (!isJsonContentType(request.getContentType())) {
      writeError(
          response,
          HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE,
          "Content-Type must be application/json.");
      return;
    }

    String rawJson = readBoundedBody(request, response);
    if (rawJson == null) {
      return;
    }

    RegistrationRequest parsed = parseStrictRegistrationRequest(rawJson, response);
    if (parsed == null) {
      return;
    }

    HopUser created;
    try {
      created = userStoreSupplier.get().registerUser(parsed.username(), parsed.password());
    } catch (IllegalArgumentException e) {
      writeError(response, HttpServletResponse.SC_BAD_REQUEST, safeValidationMessage(e));
      return;
    } catch (DuplicateUserException e) {
      writeError(response, HttpServletResponse.SC_CONFLICT, "Username already exists.");
      return;
    } catch (AppDbException e) {
      LOG.log(Level.WARNING, "User registration service unavailable due to repository error.");
      writeError(
          response,
          HttpServletResponse.SC_SERVICE_UNAVAILABLE,
          "User registration service is temporarily unavailable.");
      return;
    } catch (RuntimeException e) {
      LOG.log(
          Level.SEVERE,
          "Unexpected runtime failure during user registration ({0}).",
          e.getClass().getSimpleName());
      writeError(
          response,
          HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
          "Unable to process registration request.");
      return;
    }

    Map<String, Object> successBody = new LinkedHashMap<>();
    successBody.put("message", "User created successfully.");
    successBody.put("username", created.getUsername());
    writeJson(response, HttpServletResponse.SC_CREATED, successBody);
  }

  private HopSecurityContext authenticateAndResolveContext(
      HttpServletRequest request, HttpServletResponse response, HopSecurityConfig config)
      throws IOException {
    Principal principal;
    try {
      principal = request.getUserPrincipal();
    } catch (UnsupportedOperationException e) {
      principal = null;
    }

    if (principal == null
        || principal.getName() == null
        || principal.getName().isBlank()
        || HopSecurityContext.ANONYMOUS_USERNAME.equalsIgnoreCase(principal.getName().trim())) {
      writeUnauthorized(request, response);
      return null;
    }

    String username = principal.getName().trim();
    Set<String> containerRoles =
        HopSecurityContextResolver.collectKnownContainerRoles(request::isUserInRole);
    HopSecurityContext context =
        HopSecurityContextResolver.resolve(username, containerRoles, config);
    if (context == null || context.isUnrestricted() || !context.isAuthenticated()) {
      writeError(response, HttpServletResponse.SC_FORBIDDEN, "Authentication context invalid.");
      return null;
    }
    return context;
  }

  private static boolean isCrossSiteAllowed(HttpServletRequest request, CrossSitePolicy policy) {
    if (policy == CrossSitePolicy.OFF) {
      return true;
    }
    if (!policy.allows(headerValues(request, "Sec-Fetch-Site"))) {
      return false;
    }

    List<String> origins = headerValues(request, "Origin");
    if (origins.size() > 1) {
      return false;
    }
    if (!origins.isEmpty()) {
      return matchesPublicOrigin(origins.get(0), request);
    }

    List<String> referers = headerValues(request, "Referer");
    if (referers.size() > 1) {
      return false;
    }
    if (!referers.isEmpty()) {
      String referer = referers.get(0);
      if (!referer.isBlank()) {
        return matchesPublicOrigin(referer, request);
      }
    }
    return true;
  }

  private static boolean matchesPublicOrigin(String candidateHeader, HttpServletRequest request) {
    String candidateOrigin = normalizeUriOrigin(candidateHeader);
    if (candidateOrigin == null) {
      return false;
    }
    String expectedOrigin = resolveExpectedOrigin(request);
    return expectedOrigin != null && expectedOrigin.equals(candidateOrigin);
  }

  private static String normalizeUriOrigin(String raw) {
    if (raw == null) {
      return null;
    }
    String trimmed = raw.trim();
    if (trimmed.isEmpty() || "null".equalsIgnoreCase(trimmed)) {
      return null;
    }
    URI uri;
    try {
      uri = URI.create(trimmed);
    } catch (IllegalArgumentException e) {
      return null;
    }
    String scheme = uri.getScheme();
    String host = uri.getHost();
    if (scheme == null || host == null || host.isBlank()) {
      return null;
    }
    scheme = scheme.toLowerCase(Locale.ROOT);
    if (!"http".equals(scheme) && !"https".equals(scheme)) {
      return null;
    }
    return formatOrigin(scheme, host.toLowerCase(Locale.ROOT), uri.getPort());
  }

  private static String resolveExpectedOrigin(HttpServletRequest request) {
    String scheme = firstForwardedValue(request.getHeader("X-Forwarded-Proto"));
    if (scheme == null || scheme.isBlank()) {
      scheme = request.getScheme();
    }
    if (scheme == null || scheme.isBlank()) {
      scheme = "http";
    }
    scheme = scheme.trim().toLowerCase(Locale.ROOT);

    String hostHeader = firstForwardedValue(request.getHeader("X-Forwarded-Host"));
    if (hostHeader == null || hostHeader.isBlank()) {
      hostHeader = request.getHeader("Host");
    }

    String host;
    int port = -1;
    if (hostHeader != null && !hostHeader.isBlank()) {
      hostHeader = hostHeader.trim();
      if (hostHeader.startsWith("[")) {
        int endBracket = hostHeader.indexOf(']');
        if (endBracket < 1) {
          return null;
        }
        host = hostHeader.substring(0, endBracket + 1);
        if (hostHeader.length() > endBracket + 1 && hostHeader.charAt(endBracket + 1) == ':') {
          port = parsePort(hostHeader.substring(endBracket + 2));
          if (port < 0) {
            return null;
          }
        }
      } else {
        int colon = hostHeader.indexOf(':');
        if (colon > 0) {
          if (hostHeader.indexOf(':', colon + 1) >= 0) {
            return null;
          }
          host = hostHeader.substring(0, colon);
          port = parsePort(hostHeader.substring(colon + 1));
          if (port < 0) {
            return null;
          }
        } else {
          host = hostHeader;
        }
      }
    } else {
      host = request.getServerName();
      port = request.getServerPort();
    }

    String forwardedPort = firstForwardedValue(request.getHeader("X-Forwarded-Port"));
    if (forwardedPort != null && !forwardedPort.isBlank() && port < 0) {
      port = parsePort(forwardedPort);
      if (port < 0) {
        return null;
      }
    }

    if (host == null || host.isBlank()) {
      return null;
    }
    return formatOrigin(scheme, host.toLowerCase(Locale.ROOT), port);
  }

  private static int parsePort(String value) {
    try {
      int port = Integer.parseInt(value.trim());
      return (port > 0 && port <= 65535) ? port : -1;
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  private static String formatOrigin(String scheme, String host, int port) {
    boolean defaultPort =
        ("http".equals(scheme) && port == 80)
            || ("https".equals(scheme) && port == 443)
            || port <= 0;
    return defaultPort ? scheme + "://" + host : scheme + "://" + host + ":" + port;
  }

  private static String firstForwardedValue(String header) {
    if (header == null || header.isBlank()) {
      return null;
    }
    int comma = header.indexOf(',');
    String first = comma >= 0 ? header.substring(0, comma) : header;
    String trimmed = first.trim();
    return trimmed.isEmpty() ? null : trimmed;
  }

  private static List<String> headerValues(HttpServletRequest request, String name) {
    Enumeration<String> values = request.getHeaders(name);
    if (values == null) {
      return List.of();
    }
    return Collections.list(values);
  }

  private static boolean isJsonContentType(String contentType) {
    if (contentType == null || contentType.isBlank()) {
      return false;
    }
    int semi = contentType.indexOf(';');
    String mediaType = (semi >= 0 ? contentType.substring(0, semi) : contentType).trim();
    return "application/json".equalsIgnoreCase(mediaType);
  }

  private static String readBoundedBody(HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    long declaredLength = request.getContentLengthLong();
    if (declaredLength > MAX_REQUEST_BODY_BYTES) {
      writeError(
          response, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, "Request body is too large.");
      return null;
    }

    InputStream in = request.getInputStream();
    if (in == null) {
      writeError(response, HttpServletResponse.SC_BAD_REQUEST, "Invalid registration request.");
      return null;
    }

    ByteArrayOutputStream buffer = new ByteArrayOutputStream(256);
    byte[] chunk = new byte[512];
    int total = 0;
    int read;
    while ((read = in.read(chunk)) != -1) {
      total += read;
      if (total > MAX_REQUEST_BODY_BYTES) {
        writeError(
            response,
            HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE,
            "Request body is too large.");
        return null;
      }
      buffer.write(chunk, 0, read);
    }

    if (total == 0) {
      writeError(response, HttpServletResponse.SC_BAD_REQUEST, "Request body is required.");
      return null;
    }

    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(buffer.toByteArray()))
          .toString();
    } catch (CharacterCodingException e) {
      writeError(response, HttpServletResponse.SC_BAD_REQUEST, "Invalid UTF-8 request body.");
      return null;
    }
  }

  private static RegistrationRequest parseStrictRegistrationRequest(
      String rawJson, HttpServletResponse response) throws IOException {
    if (rawJson.isBlank()) {
      writeError(response, HttpServletResponse.SC_BAD_REQUEST, "Request body is required.");
      return null;
    }

    JsonNode root;
    try {
      root = STRICT_OBJECT_MAPPER.readTree(rawJson);
    } catch (JsonProcessingException e) {
      writeError(response, HttpServletResponse.SC_BAD_REQUEST, "Malformed JSON request body.");
      return null;
    }

    if (root == null || !root.isObject()) {
      writeError(
          response, HttpServletResponse.SC_BAD_REQUEST, "Request body must be a JSON object.");
      return null;
    }

    Iterator<String> fieldNames = root.fieldNames();
    while (fieldNames.hasNext()) {
      String field = fieldNames.next();
      if (!FIELD_USERNAME.equals(field) && !FIELD_PASSWORD.equals(field)) {
        writeError(
            response,
            HttpServletResponse.SC_BAD_REQUEST,
            "Request body contains unsupported fields.");
        return null;
      }
    }

    if (!root.has(FIELD_USERNAME) || !root.has(FIELD_PASSWORD) || root.size() != 2) {
      writeError(
          response, HttpServletResponse.SC_BAD_REQUEST, "Username and password are required.");
      return null;
    }

    JsonNode usernameNode = root.get(FIELD_USERNAME);
    JsonNode passwordNode = root.get(FIELD_PASSWORD);
    if (!usernameNode.isTextual() || !passwordNode.isTextual()) {
      writeError(
          response, HttpServletResponse.SC_BAD_REQUEST, "Username and password must be strings.");
      return null;
    }

    return new RegistrationRequest(usernameNode.textValue(), passwordNode.textValue());
  }

  private static ObjectMapper createStrictObjectMapper() {
    ObjectMapper mapper = HopJson.newMapper();
    mapper.enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    mapper.enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    mapper.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    return mapper;
  }

  private static String safeValidationMessage(IllegalArgumentException e) {
    String msg = e.getMessage();
    return (msg == null || msg.isBlank()) ? "Invalid registration request." : msg;
  }

  private static void writeUnauthorized(HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    String challenge =
        HopBearerSupport.bearerToken(request) != null
            ? HopBearerSupport.WWW_AUTHENTICATE_BEARER
            : "Basic realm=\"" + HopBasicAuthFilter.REALM + "\"";
    response.setHeader("WWW-Authenticate", challenge);
    writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "Authentication required.");
  }

  private static void writeError(HttpServletResponse response, int status, String message)
      throws IOException {
    writeJson(response, status, Map.of("error", message));
  }

  private static void writeJson(HttpServletResponse response, int status, Object payload)
      throws IOException {
    if (response.isCommitted()) {
      return;
    }
    response.setStatus(status);
    response.setCharacterEncoding(StandardCharsets.UTF_8.name());
    response.setContentType("application/json; charset=UTF-8");
    response.setHeader("Cache-Control", "no-store");
    response.getWriter().write(STRICT_OBJECT_MAPPER.writeValueAsString(payload));
  }

  private record RegistrationRequest(String username, String password) {}
}
