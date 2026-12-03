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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.Principal;
import java.time.Duration;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.apache.hop.core.json.HopJson;
import org.apache.hop.core.logging.HopLogStore;
import org.apache.hop.core.security.CrossSitePolicy;
import org.apache.hop.core.security.HopJdbcTokenService;
import org.apache.hop.core.security.HopRole;
import org.apache.hop.core.security.HopSecurityBootstrapTestSupport;
import org.apache.hop.core.security.HopSecurityConfig;
import org.apache.hop.core.security.HopSecurityContext;
import org.apache.hop.core.security.HopUser;
import org.apache.hop.core.security.HopUserStore;
import org.apache.hop.core.security.Permission;
import org.apache.hop.core.security.repository.AppDbException;
import org.apache.hop.core.security.repository.DuplicateUserException;
import org.apache.hop.core.security.repository.IHopUserRepository;
import org.apache.hop.www.CrossSiteRequestFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Unit and filter-chain tests for {@link HopUserRegistrationServlet}. */
class HopUserRegistrationServletTest {

  private static final ObjectMapper JSON = HopJson.newMapper();

  @TempDir static Path configFolder;

  private HopUserRegistrationServlet servlet;
  private IHopUserRepository repo;
  private HopUserStore store;

  @BeforeAll
  static void initEnv() {
    System.setProperty("HOP_CONFIG_FOLDER", configFolder.toAbsolutePath().toString());
    HopLogStore.init();
  }

  @BeforeEach
  void setUp() {
    HopUserStore.reset();
    HopSecurityConfig.clearCache();
    HopSecurityBootstrapTestSupport.resetBootstrap();
    System.clearProperty(HopSecurityConfig.ENV_REGISTRATION_POLICY);
    System.clearProperty(CrossSitePolicy.CONFIG_KEY);

    repo = inMemoryRepo();
    store = HopUserStore.initializeWithRepository(repo);
    store.upsertUser("BootAdmin", "AdminPass1!", List.of(HopRole.ADMIN.getId()));
    store.upsertUser("etluser", "UserPass1!", List.of(HopRole.USER.getId()));
    store.upsertUser("opsuser", "OpsPass1!", List.of(HopRole.OPERATOR.getId()));
    store.upsertUser("viewer", "ViewPass1!", List.of(HopRole.READ_ONLY.getId()));

    configureSecurity(
        HopSecurityConfig.AuthMode.BASIC, HopSecurityConfig.RegistrationPolicy.ADMIN_ONLY);
    servlet = new HopUserRegistrationServlet();
  }

  @AfterEach
  void tearDown() {
    System.clearProperty(HopSecurityConfig.ENV_REGISTRATION_POLICY);
    System.clearProperty(CrossSitePolicy.CONFIG_KEY);
    HopUserStore.reset();
    HopSecurityConfig.clearCache();
    HopSecurityBootstrapTestSupport.resetBootstrap();
  }

  @Test
  void adminRegistrationSucceedsReturnsExactTwoKeyJsonAndGrantsEtlUserPermissionsOnly()
      throws Exception {
    List<LogRecord> logs = new CopyOnWriteArrayList<>();
    Handler captureHandler = captureLogs(logs);
    Logger servletLogger = Logger.getLogger(HopUserRegistrationServlet.class.getName());
    servletLogger.addHandler(captureHandler);
    try {
      String clearPassword = "MySecretPassword9!";
      HttpServletRequest req =
          postJsonRequest(
              "{\"username\":\"  Alice.Dev@Corp  \",\"password\":\"" + clearPassword + "\"}");
      wirePrincipal(req, "BootAdmin", Set.of("admin", "hop-admin"));
      RespRecorder resp = new RespRecorder();

      servlet.service(req, resp.response);

      assertEquals(HttpServletResponse.SC_CREATED, resp.status);
      assertEquals("application/json; charset=UTF-8", resp.contentType);
      assertEquals("no-store", resp.headers.get("Cache-Control"));

      JsonNode body = JSON.readTree(resp.body.toString());
      assertEquals(2, body.size());
      assertEquals("User created successfully.", body.get("message").textValue());
      assertEquals("alice.dev@corp", body.get("username").textValue());
      assertFalse(body.has("roles"));
      assertFalse(body.has("enabled"));
      assertFalse(body.has("password"));
      assertFalse(body.has("passwordHash"));

      // Stored account uses standard USER role and authenticates cleanly
      HopUser persisted = store.authenticate("ALICE.DEV@CORP", clearPassword).orElseThrow();
      assertEquals("alice.dev@corp", persisted.getUsername());
      assertEquals(List.of(HopRole.USER.getId()), persisted.getRoles());
      assertTrue(persisted.isEnabled());

      HopSecurityContext registeredCtx = HopUserStore.toSecurityContext(persisted);
      assertTrue(registeredCtx.allows(Permission.FILE_CREATE));
      assertTrue(registeredCtx.allows(Permission.FILE_SAVE));
      assertTrue(registeredCtx.allows(Permission.FILE_DELETE));
      assertTrue(registeredCtx.allows(Permission.RUN_EXECUTE));
      assertTrue(registeredCtx.allows(Permission.METADATA_WRITE));
      assertFalse(registeredCtx.allows(Permission.SECURITY_MANAGE));

      // Newly registered user cannot register another user
      HttpServletRequest subReq =
          postJsonRequest("{\"username\":\"seconduser\",\"password\":\"Secret123\"}");
      wirePrincipal(subReq, persisted.getUsername(), Set.of("user", "hop-user"));
      RespRecorder subResp = new RespRecorder();
      servlet.service(subReq, subResp.response);
      assertEquals(HttpServletResponse.SC_FORBIDDEN, subResp.status);

      // No clear password or PBKDF2 hash logged
      String allLogMessages =
          logs.stream().map(LogRecord::getMessage).reduce("", (a, b) -> a + "\n" + b);
      assertFalse(allLogMessages.contains(clearPassword));
      assertFalse(allLogMessages.contains(persisted.getPasswordHash()));
    } finally {
      servletLogger.removeHandler(captureHandler);
    }
  }

  @Test
  void filterChainBasicBearerAndUnauthenticatedBehaviorsWorkEndToEnd() throws Exception {
    CrossSiteRequestFilter crossSite = new CrossSiteRequestFilter();
    crossSite.init(null);
    HopBasicAuthFilter basicAuth = new HopBasicAuthFilter();

    // 1. Unauthenticated request receives 401 without /login redirect, even with Accept: text/html
    HttpServletRequest unauthReq =
        postJsonRequest("{\"username\":\"newuser\",\"password\":\"Secret123\"}");
    when(unauthReq.getHeader("Accept")).thenReturn("text/html,*/*");
    RespRecorder unauthResp = new RespRecorder();
    invokeChain(unauthReq, unauthResp.response, crossSite, basicAuth, null, servlet);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, unauthResp.status);
    assertFalse(unauthResp.redirected);

    // 2. Unauthenticated request still gets 401 when policy is DISABLED (no policy probe leak)
    configureSecurity(
        HopSecurityConfig.AuthMode.BASIC, HopSecurityConfig.RegistrationPolicy.DISABLED);
    HttpServletRequest probeReq =
        postJsonRequest("{\"username\":\"newuser\",\"password\":\"Secret123\"}");
    RespRecorder probeResp = new RespRecorder();
    invokeChain(probeReq, probeResp.response, crossSite, basicAuth, null, servlet);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, probeResp.status);

    // 3. Authenticated BASIC header admin creates user when policy is ADMIN_ONLY
    configureSecurity(
        HopSecurityConfig.AuthMode.BASIC, HopSecurityConfig.RegistrationPolicy.ADMIN_ONLY);
    HttpServletRequest basicAdminReq =
        postJsonRequest("{\"username\":\"basiccreated\",\"password\":\"Secret123\"}");
    String creds =
        Base64.getEncoder()
            .encodeToString("BootAdmin:AdminPass1!".getBytes(StandardCharsets.UTF_8));
    when(basicAdminReq.getHeader("Authorization")).thenReturn("Basic " + creds);
    RespRecorder basicAdminResp = new RespRecorder();
    invokeChain(basicAdminReq, basicAdminResp.response, crossSite, basicAuth, null, servlet);
    assertEquals(HttpServletResponse.SC_CREATED, basicAdminResp.status);

    // 4. Authenticated Bearer (Hop JDBC HMAC JWT) Admin creates user
    String adminJwt =
        HopJdbcTokenService.issue(
                "BootAdmin", List.of(HopRole.ADMIN.getId()), Duration.ofMinutes(5))
            .token();
    HttpServletRequest bearerReq =
        postJsonRequest("{\"username\":\"bearercreated\",\"password\":\"Secret123\"}");
    when(bearerReq.getHeader("Authorization")).thenReturn("Bearer " + adminJwt);
    RespRecorder bearerResp = new RespRecorder();
    invokeChain(bearerReq, bearerResp.response, crossSite, basicAuth, null, servlet);
    assertEquals(HttpServletResponse.SC_CREATED, bearerResp.status);

    // 5. Authenticated BASIC non-admin user gets 403
    HttpServletRequest nonAdminReq =
        postJsonRequest("{\"username\":\"shouldfail\",\"password\":\"Secret123\"}");
    String userCreds =
        Base64.getEncoder().encodeToString("etluser:UserPass1!".getBytes(StandardCharsets.UTF_8));
    when(nonAdminReq.getHeader("Authorization")).thenReturn("Basic " + userCreds);
    RespRecorder nonAdminResp = new RespRecorder();
    invokeChain(nonAdminReq, nonAdminResp.response, crossSite, basicAuth, null, servlet);
    assertEquals(HttpServletResponse.SC_FORBIDDEN, nonAdminResp.status);
  }

  @Test
  void policyDisabledInvalidAndNonBasicModesRejectWith403() throws Exception {
    // Default / DISABLED rejects Admin
    configureSecurity(
        HopSecurityConfig.AuthMode.BASIC, HopSecurityConfig.RegistrationPolicy.DISABLED);
    HttpServletRequest disabledReq =
        postJsonRequest("{\"username\":\"bob\",\"password\":\"Secret123\"}");
    wirePrincipal(disabledReq, "BootAdmin", Set.of("admin", "hop-admin"));
    RespRecorder disabledResp = new RespRecorder();
    servlet.service(disabledReq, disabledResp.response);
    assertEquals(HttpServletResponse.SC_FORBIDDEN, disabledResp.status);

    // Invalid policy property fails closed to DISABLED (403)
    configureSecurity(
        HopSecurityConfig.AuthMode.BASIC, HopSecurityConfig.RegistrationPolicy.ADMIN_ONLY);
    System.setProperty(HopSecurityConfig.ENV_REGISTRATION_POLICY, "PUBLIC");
    HttpServletRequest badPolicyReq =
        postJsonRequest("{\"username\":\"bob\",\"password\":\"Secret123\"}");
    wirePrincipal(badPolicyReq, "BootAdmin", Set.of("admin", "hop-admin"));
    RespRecorder badPolicyResp = new RespRecorder();
    servlet.service(badPolicyReq, badPolicyResp.response);
    assertEquals(HttpServletResponse.SC_FORBIDDEN, badPolicyResp.status);
    System.clearProperty(HopSecurityConfig.ENV_REGISTRATION_POLICY);

    // Non-BASIC modes (NONE, EXTERNAL, OAUTH2) reject with 403 even with ADMIN_ONLY
    for (HopSecurityConfig.AuthMode mode :
        List.of(
            HopSecurityConfig.AuthMode.NONE,
            HopSecurityConfig.AuthMode.EXTERNAL,
            HopSecurityConfig.AuthMode.OAUTH2)) {
      configureSecurity(mode, HopSecurityConfig.RegistrationPolicy.ADMIN_ONLY);
      HttpServletRequest modeReq =
          postJsonRequest("{\"username\":\"bob\",\"password\":\"Secret123\"}");
      if (mode != HopSecurityConfig.AuthMode.NONE) {
        wirePrincipal(modeReq, "BootAdmin", Set.of("admin", "hop-admin"));
      }
      RespRecorder modeResp = new RespRecorder();
      servlet.service(modeReq, modeResp.response);
      assertEquals(
          HttpServletResponse.SC_FORBIDDEN, modeResp.status, "Expected 403 in mode " + mode);
    }

    // OAUTH2 upstream filter preserves 401 when unauthenticated, and authenticated OIDC Admin gets
    // 403
    configureSecurity(
        HopSecurityConfig.AuthMode.OAUTH2, HopSecurityConfig.RegistrationPolicy.ADMIN_ONLY);
    CrossSiteRequestFilter crossSite = new CrossSiteRequestFilter();
    crossSite.init(null);
    HopOidcAuthFilter oidcFilter = new HopOidcAuthFilter();
    HttpServletRequest unauthOidc =
        postJsonRequest("{\"username\":\"bob\",\"password\":\"Secret123\"}");
    RespRecorder unauthOidcResp = new RespRecorder();
    invokeChain(unauthOidc, unauthOidcResp.response, crossSite, null, oidcFilter, servlet);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, unauthOidcResp.status);

    String oidcBearer =
        HopJdbcTokenService.issue(
                "BootAdmin", List.of(HopRole.ADMIN.getId()), Duration.ofMinutes(5))
            .token();
    HttpServletRequest authOidc =
        postJsonRequest("{\"username\":\"bob\",\"password\":\"Secret123\"}");
    when(authOidc.getHeader("Authorization")).thenReturn("Bearer " + oidcBearer);
    RespRecorder authOidcResp = new RespRecorder();
    invokeChain(authOidc, authOidcResp.response, crossSite, null, oidcFilter, servlet);
    assertEquals(HttpServletResponse.SC_FORBIDDEN, authOidcResp.status);
  }

  @Test
  void authorizationRejectsAnonymousBlankAndNonAdminRoles() throws Exception {
    for (String role : List.of("user", "operator", "readonly")) {
      HttpServletRequest req = postJsonRequest("{\"username\":\"bob\",\"password\":\"Secret123\"}");
      wirePrincipal(req, "nonadmin", Set.of(role));
      RespRecorder resp = new RespRecorder();
      servlet.service(req, resp.response);
      assertEquals(HttpServletResponse.SC_FORBIDDEN, resp.status);
    }

    // Null / blank / anonymous principal -> 401
    for (String badPrincipal : List.of("", "   ", HopSecurityContext.ANONYMOUS_USERNAME)) {
      HttpServletRequest req = postJsonRequest("{\"username\":\"bob\",\"password\":\"Secret123\"}");
      Principal p = () -> badPrincipal;
      when(req.getUserPrincipal()).thenReturn(p);
      RespRecorder resp = new RespRecorder();
      servlet.service(req, resp.response);
      assertEquals(HttpServletResponse.SC_UNAUTHORIZED, resp.status);
    }

    HttpServletRequest nullPrincipal =
        postJsonRequest("{\"username\":\"bob\",\"password\":\"Secret123\"}");
    RespRecorder nullResp = new RespRecorder();
    servlet.service(nullPrincipal, nullResp.response);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, nullResp.status);
  }

  @Test
  void duplicateUserReturns409CaseInsensitivelyWithoutOverwrite() throws Exception {
    String originalAdminHash = store.findUser("BootAdmin").orElseThrow().getPasswordHash();
    HttpServletRequest dupAdmin =
        postJsonRequest("{\"username\":\"  BOOTADMIN  \",\"password\":\"AttackerPass9\"}");
    wirePrincipal(dupAdmin, "BootAdmin", Set.of("admin"));
    RespRecorder dupResp = new RespRecorder();

    servlet.service(dupAdmin, dupResp.response);
    assertEquals(HttpServletResponse.SC_CONFLICT, dupResp.status);
    assertEquals(originalAdminHash, store.findUser("BootAdmin").orElseThrow().getPasswordHash());
    assertTrue(store.authenticate("BootAdmin", "AdminPass1!").isPresent());
  }

  @Test
  void validatesMethodsContentTypeBodySizeAndStrictJson() throws Exception {
    // 405 Method Not Allowed
    for (String method : List.of("GET", "PUT", "DELETE", "PATCH", "OPTIONS")) {
      HttpServletRequest req = mock(HttpServletRequest.class);
      when(req.getMethod()).thenReturn(method);
      RespRecorder resp = new RespRecorder();
      servlet.service(req, resp.response);
      assertEquals(HttpServletResponse.SC_METHOD_NOT_ALLOWED, resp.status);
      assertEquals("POST", resp.headers.get("Allow"));
    }

    // 415 Unsupported Media Type
    for (String badType :
        List.of("", "text/plain", "application/x-www-form-urlencoded", "multipart/form-data")) {
      HttpServletRequest req =
          postRequestWithTypeAndBytes(
              badType,
              "{\"username\":\"u1\",\"password\":\"Secret1\"}".getBytes(StandardCharsets.UTF_8));
      wirePrincipal(req, "BootAdmin", Set.of("admin"));
      RespRecorder resp = new RespRecorder();
      servlet.service(req, resp.response);
      assertEquals(HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE, resp.status);
    }

    // 413 Request Too Large (declared Content-Length AND chunked Content-Length=-1)
    byte[] oversized =
        ("{\"username\":\"abc\",\"password\":\"" + "x".repeat(5000) + "\"}")
            .getBytes(StandardCharsets.UTF_8);
    HttpServletRequest declaredBig =
        postRequestWithTypeAndBytes("application/json", oversized, oversized.length);
    wirePrincipal(declaredBig, "BootAdmin", Set.of("admin"));
    RespRecorder declaredBigResp = new RespRecorder();
    servlet.service(declaredBig, declaredBigResp.response);
    assertEquals(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, declaredBigResp.status);

    HttpServletRequest chunkedBig = postRequestWithTypeAndBytes("application/json", oversized, -1);
    wirePrincipal(chunkedBig, "BootAdmin", Set.of("admin"));
    RespRecorder chunkedBigResp = new RespRecorder();
    servlet.service(chunkedBig, chunkedBigResp.response);
    assertEquals(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, chunkedBigResp.status);

    // 400 Bad Request for malformed / strict schema / validation failures
    List<String> invalidJsonBodies =
        List.of(
            "",
            "   ",
            "{bad json",
            "[]",
            "\"just a string\"",
            "null",
            "{}",
            "{\"username\":\"onlyuser\"}",
            "{\"password\":\"onlypass1\"}",
            "{\"username\":\"newuser\",\"password\":\"Secret12\",\"roles\":[\"admin\"]}",
            "{\"username\":\"newuser\",\"password\":\"Secret12\",\"enabled\":false}",
            "{\"username\":\"newuser\",\"password\":\"Secret12\",\"extra\":\"x\"}",
            "{\"username\":\"a\",\"username\":\"b\",\"password\":\"Secret12\"}",
            "{\"username\":\"newuser\",\"password\":\"Secret12\"} trailing",
            "{\"username\":12345,\"password\":\"Secret12\"}",
            "{\"username\":\"newuser\",\"password\":true}",
            "{\"username\":null,\"password\":\"Secret12\"}",
            "{\"username\":\"newuser\",\"password\":null}",
            "{\"username\":\"ab\",\"password\":\"Secret12\"}",
            "{\"username\":\"bad/user\",\"password\":\"Secret12\"}",
            "{\"username\":\"newuser\",\"password\":\"12345\"}");

    for (String badJson : invalidJsonBodies) {
      HttpServletRequest req = postJsonRequest(badJson);
      wirePrincipal(req, "BootAdmin", Set.of("admin"));
      RespRecorder resp = new RespRecorder();
      servlet.service(req, resp.response);
      assertEquals(HttpServletResponse.SC_BAD_REQUEST, resp.status, "Body: " + badJson);
    }

    // Invalid UTF-8 bytes -> 400
    HttpServletRequest badUtf8 =
        postRequestWithTypeAndBytes("application/json", new byte[] {(byte) 0xFF, (byte) 0xFE}, 2);
    wirePrincipal(badUtf8, "BootAdmin", Set.of("admin"));
    RespRecorder badUtf8Resp = new RespRecorder();
    servlet.service(badUtf8, badUtf8Resp.response);
    assertEquals(HttpServletResponse.SC_BAD_REQUEST, badUtf8Resp.status);
  }

  @Test
  void crossSiteAndReverseProxyOriginChecksWorkCorrectly() throws Exception {
    CrossSiteRequestFilter crossSite = new CrossSiteRequestFilter();
    crossSite.init(null);
    HopBasicAuthFilter basicAuth = new HopBasicAuthFilter();

    // 1. Cross-site Sec-Fetch-Site rejected at filter + servlet (403)
    HttpServletRequest csReq =
        postJsonRequest("{\"username\":\"csuser\",\"password\":\"Secret123\"}");
    wirePrincipal(csReq, "BootAdmin", Set.of("admin"));
    when(csReq.getHeaders("Sec-Fetch-Site"))
        .thenReturn(Collections.enumeration(List.of("cross-site")));
    RespRecorder csFilterResp = new RespRecorder();
    invokeChain(csReq, csFilterResp.response, crossSite, basicAuth, null, servlet);
    assertEquals(HttpServletResponse.SC_FORBIDDEN, csFilterResp.status);

    RespRecorder csServletResp = new RespRecorder();
    when(csReq.getHeaders("Sec-Fetch-Site"))
        .thenReturn(Collections.enumeration(List.of("cross-site")));
    servlet.service(csReq, csServletResp.response);
    assertEquals(HttpServletResponse.SC_FORBIDDEN, csServletResp.status);

    // 2. Origin mismatch and Origin: null rejected even when Sec-Fetch-Site absent (403)
    HttpServletRequest badOrigin =
        postJsonRequest("{\"username\":\"csuser\",\"password\":\"Secret123\"}");
    wirePrincipal(badOrigin, "BootAdmin", Set.of("admin"));
    when(badOrigin.getHeader("Host")).thenReturn("hop.example.com");
    when(badOrigin.getHeaders("Origin"))
        .thenReturn(Collections.enumeration(List.of("https://evil.example.com")));
    RespRecorder badOriginResp = new RespRecorder();
    servlet.service(badOrigin, badOriginResp.response);
    assertEquals(HttpServletResponse.SC_FORBIDDEN, badOriginResp.status);

    HttpServletRequest nullOrigin =
        postJsonRequest("{\"username\":\"csuser\",\"password\":\"Secret123\"}");
    wirePrincipal(nullOrigin, "BootAdmin", Set.of("admin"));
    when(nullOrigin.getHeaders("Origin")).thenReturn(Collections.enumeration(List.of("null")));
    RespRecorder nullOriginResp = new RespRecorder();
    servlet.service(nullOrigin, nullOriginResp.response);
    assertEquals(HttpServletResponse.SC_FORBIDDEN, nullOriginResp.status);

    // 3. Mismatched Referer rejected when Origin absent (403)
    HttpServletRequest badReferer =
        postJsonRequest("{\"username\":\"csuser\",\"password\":\"Secret123\"}");
    wirePrincipal(badReferer, "BootAdmin", Set.of("admin"));
    when(badReferer.getHeader("Host")).thenReturn("hop.example.com");
    when(badReferer.getHeaders("Referer"))
        .thenReturn(Collections.enumeration(List.of("http://evil.example.com/attack.html")));
    RespRecorder badRefererResp = new RespRecorder();
    servlet.service(badReferer, badRefererResp.response);
    assertEquals(HttpServletResponse.SC_FORBIDDEN, badRefererResp.status);

    // 4. Reverse-proxied same-origin HTTPS request (X-Forwarded-Proto/Host + internal HTTP backend)
    // -> 201
    HttpServletRequest proxyReq =
        postJsonRequest("{\"username\":\"proxyuser\",\"password\":\"Secret123\"}");
    wirePrincipal(proxyReq, "BootAdmin", Set.of("admin"));
    when(proxyReq.getScheme()).thenReturn("http");
    when(proxyReq.getServerName()).thenReturn("tomcat-internal");
    when(proxyReq.getServerPort()).thenReturn(8080);
    when(proxyReq.getHeader("X-Forwarded-Proto")).thenReturn("https");
    when(proxyReq.getHeader("X-Forwarded-Host")).thenReturn("etl.corp.example");
    when(proxyReq.getHeaders("Sec-Fetch-Site"))
        .thenReturn(Collections.enumeration(List.of("same-origin")));
    when(proxyReq.getHeaders("Origin"))
        .thenReturn(Collections.enumeration(List.of("https://etl.corp.example")));
    RespRecorder proxyResp = new RespRecorder();
    servlet.service(proxyReq, proxyResp.response);
    assertEquals(HttpServletResponse.SC_CREATED, proxyResp.status);
  }

  @Test
  void mapsDbAndRuntimeFailuresSafelyAndDoesNotCatchJvmError() throws Exception {
    // AppDbException -> 503 sanitized
    HopUserStore dbFailStore =
        HopUserStore.initializeWithRepository(
            throwingRepo(
                new AppDbException("jdbc:postgresql://dbhost/hop password=sa1 SQLState=08001")));
    HopUserRegistrationServlet dbFailServlet =
        new HopUserRegistrationServlet(HopSecurityConfig::load, () -> dbFailStore);
    HttpServletRequest dbReq =
        postJsonRequest("{\"username\":\"alice\",\"password\":\"Secret123\"}");
    wirePrincipal(dbReq, "BootAdmin", Set.of("admin"));
    RespRecorder dbResp = new RespRecorder();
    dbFailServlet.service(dbReq, dbResp.response);
    assertEquals(HttpServletResponse.SC_SERVICE_UNAVAILABLE, dbResp.status);
    String dbOut = dbResp.body.toString();
    assertFalse(dbOut.contains("jdbc:postgresql"));
    assertFalse(dbOut.contains("sa1"));
    assertFalse(dbOut.contains("08001"));

    // Unexpected RuntimeException -> 500 generic
    HopUserStore runtimeFailStore =
        HopUserStore.initializeWithRepository(
            throwingRepo(new IllegalStateException("sensitive internal state")));
    HopUserRegistrationServlet runtimeFailServlet =
        new HopUserRegistrationServlet(HopSecurityConfig::load, () -> runtimeFailStore);
    HttpServletRequest rtReq =
        postJsonRequest("{\"username\":\"alice\",\"password\":\"Secret123\"}");
    wirePrincipal(rtReq, "BootAdmin", Set.of("admin"));
    RespRecorder rtResp = new RespRecorder();
    runtimeFailServlet.service(rtReq, rtResp.response);
    assertEquals(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, rtResp.status);
    assertFalse(rtResp.body.toString().contains("sensitive internal state"));

    // JVM Error is NOT caught
    HopUserStore errorStore =
        HopUserStore.initializeWithRepository(throwingRepo(new AssertionError("fatal error")));
    HopUserRegistrationServlet errorServlet =
        new HopUserRegistrationServlet(HopSecurityConfig::load, () -> errorStore);
    HttpServletRequest errReq =
        postJsonRequest("{\"username\":\"alice\",\"password\":\"Secret123\"}");
    wirePrincipal(errReq, "BootAdmin", Set.of("admin"));
    RespRecorder errResp = new RespRecorder();
    assertThrows(AssertionError.class, () -> errorServlet.service(errReq, errResp.response));
  }

  private static void configureSecurity(
      HopSecurityConfig.AuthMode mode, HopSecurityConfig.RegistrationPolicy policy) {
    HopSecurityConfig config = new HopSecurityConfig();
    config.setAuthMode(mode);
    config.setRegistrationPolicy(policy.name());
    HopSecurityConfig.save(config);
    HopSecurityConfig.clearCache();
  }

  private static void wirePrincipal(HttpServletRequest req, String username, Set<String> roles) {
    HopAuthenticatedPrincipal principal = new HopAuthenticatedPrincipal(username, roles);
    when(req.getUserPrincipal()).thenReturn(principal);
    when(req.isUserInRole(org.mockito.ArgumentMatchers.anyString()))
        .thenAnswer(inv -> principal.isInRole(inv.getArgument(0, String.class)));
  }

  private static HttpServletRequest postJsonRequest(String body) throws IOException {
    return postRequestWithTypeAndBytes(
        "application/json; charset=UTF-8", body.getBytes(StandardCharsets.UTF_8));
  }

  private static HttpServletRequest postRequestWithTypeAndBytes(String contentType, byte[] bytes)
      throws IOException {
    return postRequestWithTypeAndBytes(contentType, bytes, bytes.length);
  }

  private static HttpServletRequest postRequestWithTypeAndBytes(
      String contentType, byte[] bytes, long declaredLength) throws IOException {
    HttpServletRequest req = mock(HttpServletRequest.class);
    when(req.getMethod()).thenReturn("POST");
    when(req.getContextPath()).thenReturn("");
    when(req.getRequestURI()).thenReturn("/api/auth/register");
    when(req.getScheme()).thenReturn("http");
    when(req.getServerName()).thenReturn("localhost");
    when(req.getServerPort()).thenReturn(8080);
    when(req.getContentType()).thenReturn(contentType);
    when(req.getContentLengthLong()).thenReturn(declaredLength);
    when(req.getInputStream()).thenReturn(new ByteArrayServletInputStream(bytes));
    HttpSession session = mock(HttpSession.class);
    when(req.getSession(true)).thenReturn(session);
    return req;
  }

  private static void invokeChain(
      HttpServletRequest request,
      HttpServletResponse response,
      CrossSiteRequestFilter crossSite,
      HopBasicAuthFilter basicAuth,
      HopOidcAuthFilter oidcAuth,
      HopUserRegistrationServlet target)
      throws Exception {
    FilterChain leaf =
        (req, res) -> target.service((HttpServletRequest) req, (HttpServletResponse) res);
    FilterChain authChain =
        (req, res) -> {
          if (basicAuth != null) {
            basicAuth.doFilter(req, res, leaf);
          } else if (oidcAuth != null) {
            oidcAuth.doFilter(req, res, leaf);
          } else {
            leaf.doFilter(req, res);
          }
        };
    crossSite.doFilter(request, response, authChain);
  }

  private static IHopUserRepository inMemoryRepo() {
    List<HopUser> users = new CopyOnWriteArrayList<>();
    AtomicInteger reloadCalls = new AtomicInteger();
    return new IHopUserRepository() {
      @Override
      public void reload() {
        reloadCalls.incrementAndGet();
      }

      @Override
      public List<HopUser> listUsers() {
        return List.copyOf(users);
      }

      @Override
      public boolean isEmpty() {
        return users.isEmpty();
      }

      @Override
      public Optional<HopUser> findByUsername(String username) {
        if (username == null) {
          return Optional.empty();
        }
        return users.stream()
            .filter(u -> u.getUsername().equalsIgnoreCase(username.trim()))
            .findFirst();
      }

      @Override
      public synchronized HopUser saveUser(HopUser user) {
        users.removeIf(u -> u.getUsername().equalsIgnoreCase(user.getUsername().trim()));
        users.add(user);
        return user;
      }

      @Override
      public synchronized HopUser createUserIfAbsent(HopUser user) {
        if (findByUsername(user.getUsername()).isPresent()) {
          throw new DuplicateUserException("Username already exists.");
        }
        users.add(user);
        return user;
      }

      @Override
      public synchronized void replaceAllUsers(List<HopUser> newUsers) {
        users.clear();
        users.addAll(newUsers);
      }

      @Override
      public synchronized boolean deleteUser(String username) {
        return users.removeIf(u -> u.getUsername().equalsIgnoreCase(username.trim()));
      }
    };
  }

  private static IHopUserRepository throwingRepo(Throwable failure) {
    return new IHopUserRepository() {
      @Override
      public void reload() {}

      @Override
      public List<HopUser> listUsers() {
        return List.of();
      }

      @Override
      public boolean isEmpty() {
        return true;
      }

      @Override
      public Optional<HopUser> findByUsername(String username) {
        return Optional.empty();
      }

      @Override
      public HopUser saveUser(HopUser user) {
        return user;
      }

      @Override
      public HopUser createUserIfAbsent(HopUser user) {
        if (failure instanceof RuntimeException re) {
          throw re;
        }
        if (failure instanceof Error err) {
          throw err;
        }
        throw new RuntimeException(failure);
      }

      @Override
      public void replaceAllUsers(List<HopUser> newUsers) {}

      @Override
      public boolean deleteUser(String username) {
        return false;
      }
    };
  }

  private static Handler captureLogs(List<LogRecord> records) {
    return new Handler() {
      @Override
      public void publish(LogRecord record) {
        records.add(record);
      }

      @Override
      public void flush() {}

      @Override
      public void close() {}
    };
  }

  private static final class RespRecorder {
    final HttpServletResponse response = mock(HttpServletResponse.class);
    final StringWriter body = new StringWriter();
    final Map<String, String> headers = new HashMap<>();
    int status;
    String contentType;
    boolean redirected;

    RespRecorder() throws IOException {
      when(response.getWriter()).thenReturn(new PrintWriter(body, true));
      org.mockito.Mockito.doAnswer(
              inv -> {
                status = inv.getArgument(0, Integer.class);
                return null;
              })
          .when(response)
          .setStatus(org.mockito.ArgumentMatchers.anyInt());
      org.mockito.Mockito.doAnswer(
              inv -> {
                contentType = inv.getArgument(0, String.class);
                return null;
              })
          .when(response)
          .setContentType(org.mockito.ArgumentMatchers.anyString());
      org.mockito.Mockito.doAnswer(
              inv -> {
                headers.put(inv.getArgument(0, String.class), inv.getArgument(1, String.class));
                return null;
              })
          .when(response)
          .setHeader(
              org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
      org.mockito.Mockito.doAnswer(
              inv -> {
                redirected = true;
                return null;
              })
          .when(response)
          .sendRedirect(org.mockito.ArgumentMatchers.anyString());
    }
  }

  private static final class ByteArrayServletInputStream extends ServletInputStream {
    private final ByteArrayInputStream delegate;

    ByteArrayServletInputStream(byte[] bytes) {
      this.delegate = new ByteArrayInputStream(bytes);
    }

    @Override
    public int read() {
      return delegate.read();
    }

    @Override
    public int read(byte[] b, int off, int len) {
      return delegate.read(b, off, len);
    }

    @Override
    public boolean isFinished() {
      return delegate.available() == 0;
    }

    @Override
    public boolean isReady() {
      return true;
    }

    @Override
    public void setReadListener(ReadListener readListener) {}
  }
}
