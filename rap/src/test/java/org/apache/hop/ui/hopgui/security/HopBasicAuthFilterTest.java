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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.hop.core.logging.HopLogStore;
import org.apache.hop.core.security.CrossSitePolicy;
import org.apache.hop.core.security.HopJdbcTokenService;
import org.apache.hop.core.security.HopSecurityConfig;
import org.apache.hop.core.security.HopUser;
import org.apache.hop.core.security.HopUserStore;
import org.apache.hop.core.security.PasswordHasher;
import org.apache.hop.core.security.repository.AppDbException;
import org.apache.hop.core.security.repository.IHopUserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

@Isolated
class HopBasicAuthFilterTest {

  private HopBasicAuthFilter filter;
  private HttpServletRequest request;
  private HttpServletResponse response;
  private StringWriter responseBody;
  private FilterChain chain;
  private String previousCrossSitePolicy;

  @BeforeAll
  static void initLog() {
    HopLogStore.init();
  }

  @BeforeEach
  void setUp() throws Exception {
    previousCrossSitePolicy = System.getProperty(CrossSitePolicy.CONFIG_KEY);
    System.clearProperty(CrossSitePolicy.CONFIG_KEY);
    System.setProperty(HopJdbcTokenService.ENV_SECRET, "abcdefghijklmnopqrstuvwxyz012345");

    HopUserStore.reset();
    HopSecurityConfig config = new HopSecurityConfig();
    config.setAuthMode(HopSecurityConfig.AuthMode.BASIC);
    config.setCrossSitePolicy(CrossSitePolicy.SAME_SITE.getCode());
    HopSecurityConfig.save(config);

    filter = new HopBasicAuthFilter();
    request = mock(HttpServletRequest.class);
    response = mock(HttpServletResponse.class);
    chain = mock(FilterChain.class);
    responseBody = new StringWriter();
    when(response.getWriter()).thenReturn(new PrintWriter(responseBody));
    when(request.getContextPath()).thenReturn("");
    when(request.getRequestURI()).thenReturn("/hop/status");
    when(request.getMethod()).thenReturn("GET");
    when(request.getHeader("Accept")).thenReturn("application/json");
    when(request.getSession(false)).thenReturn(null);
  }

  @AfterEach
  void tearDown() {
    System.clearProperty(HopJdbcTokenService.ENV_SECRET);
    if (previousCrossSitePolicy == null) {
      System.clearProperty(CrossSitePolicy.CONFIG_KEY);
    } else {
      System.setProperty(CrossSitePolicy.CONFIG_KEY, previousCrossSitePolicy);
    }
    HopUserStore.reset();
    HopSecurityConfig config = new HopSecurityConfig();
    config.setAuthMode(HopSecurityConfig.AuthMode.NONE);
    HopSecurityConfig.save(config);
    HopSecurityConfig.clearCache();
  }

  @Test
  void validBearerIsAcceptedWithoutCreatingASession() throws Exception {
    HopJdbcTokenService.IssuedToken issued =
        HopJdbcTokenService.issue("alice", List.of("admin"), Duration.ofMinutes(5));
    when(request.getHeader("Authorization")).thenReturn("Bearer " + issued.token());

    filter.doFilter(request, response, chain);

    ArgumentCaptor<ServletRequest> captor = ArgumentCaptor.forClass(ServletRequest.class);
    verify(chain).doFilter(captor.capture(), eq(response));
    HopAuthenticatedRequest wrapped = (HopAuthenticatedRequest) captor.getValue();
    assertEquals("alice", wrapped.getUserPrincipal().getName());
    verify(request, never()).getSession(true);
  }

  @Test
  void garbageBearerReturns401WithWwwAuthenticate() throws Exception {
    when(request.getHeader("Authorization")).thenReturn("Bearer a.b.c");

    filter.doFilter(request, response, chain);

    verify(chain, never()).doFilter(any(), any());
    verify(response).setStatus(HttpServletResponse.SC_UNAUTHORIZED);
    verify(response).setHeader("WWW-Authenticate", HopBearerSupport.WWW_AUTHENTICATE_BEARER);
  }

  @Test
  void explicitBearerBeatsAnAmbientSession() throws Exception {
    HopJdbcTokenService.IssuedToken issued =
        HopJdbcTokenService.issue("bob", List.of("user"), Duration.ofMinutes(5));
    when(request.getHeader("Authorization")).thenReturn("Bearer " + issued.token());

    HttpSession session = mock(HttpSession.class);
    when(session.getAttribute(HopBasicAuthFilter.SESSION_PRINCIPAL))
        .thenReturn(new HopAuthenticatedPrincipal("alice", Set.of("admin")));
    when(request.getSession(false)).thenReturn(session);

    filter.doFilter(request, response, chain);

    ArgumentCaptor<ServletRequest> captor = ArgumentCaptor.forClass(ServletRequest.class);
    verify(chain).doFilter(captor.capture(), eq(response));
    HopAuthenticatedRequest wrapped = (HopAuthenticatedRequest) captor.getValue();
    assertEquals("bob", wrapped.getUserPrincipal().getName());
  }

  @Test
  void formLoginRejectsNullEmptyAndWhitespaceCredentialsWith400WithoutQueryingStore()
      throws Exception {
    AtomicInteger lookupCalls = new AtomicInteger();
    HopUserStore.initializeWithRepository(countingRepository(lookupCalls));

    for (String[] pair :
        new String[][] {
          {null, "secret"},
          {"alice", null},
          {"", "secret"},
          {"alice", ""},
          {"   ", "secret"},
          {"alice", "   \t  "}
        }) {
      HttpServletRequest req = mock(HttpServletRequest.class);
      HttpServletResponse resp = mock(HttpServletResponse.class);
      StringWriter body = new StringWriter();
      when(resp.getWriter()).thenReturn(new PrintWriter(body));
      when(req.getContextPath()).thenReturn("");
      when(req.getRequestURI()).thenReturn("/login");
      when(req.getMethod()).thenReturn("POST");
      when(req.getParameter("username")).thenReturn(pair[0]);
      when(req.getParameter("password")).thenReturn(pair[1]);

      filter.doFilter(req, resp, chain);

      verify(resp).setStatus(HttpServletResponse.SC_BAD_REQUEST);
      assertTrue(body.toString().contains("Please enter username and password."));
    }
    assertEquals(0, lookupCalls.get());
  }

  @Test
  void formLoginInvalidCredentialsAndDisabledAccountReturn401WithGenericMessage() throws Exception {
    HopUser disabledUser =
        new HopUser("locked", PasswordHasher.hash("CorrectPass!"), List.of("user"));
    disabledUser.setEnabled(false);
    HopUser activeUser = new HopUser("alice", PasswordHasher.hash("SecretPass!"), List.of("user"));
    HopUserStore.initializeWithRepository(inMemoryRepository(activeUser, disabledUser));

    String expectedErrorDiv =
        "<div class=\"error\" role=\"alert\">Invalid username or password.</div>";

    // Wrong password
    setupLoginPost(request, "alice", "WrongPass!", "/ui");
    filter.doFilter(request, response, chain);
    verify(response).setStatus(HttpServletResponse.SC_UNAUTHORIZED);
    String wrongPassHtml = responseBody.toString();
    assertTrue(wrongPassHtml.contains(expectedErrorDiv));

    // Unknown user
    HttpServletRequest reqUnknown = mock(HttpServletRequest.class);
    HttpServletResponse respUnknown = mock(HttpServletResponse.class);
    StringWriter unknownBody = new StringWriter();
    when(respUnknown.getWriter()).thenReturn(new PrintWriter(unknownBody));
    setupLoginPost(reqUnknown, "nobody", "SecretPass!", "/ui");
    filter.doFilter(reqUnknown, respUnknown, chain);
    verify(respUnknown).setStatus(HttpServletResponse.SC_UNAUTHORIZED);
    assertTrue(unknownBody.toString().contains(expectedErrorDiv));

    // Disabled user: identical 401 generic error, indistinguishable from wrong password / unknown
    // user
    HttpServletRequest reqDisabled = mock(HttpServletRequest.class);
    HttpServletResponse respDisabled = mock(HttpServletResponse.class);
    StringWriter disabledBody = new StringWriter();
    when(respDisabled.getWriter()).thenReturn(new PrintWriter(disabledBody));
    setupLoginPost(reqDisabled, "locked", "CorrectPass!", "/ui");
    filter.doFilter(reqDisabled, respDisabled, chain);
    verify(respDisabled).setStatus(HttpServletResponse.SC_UNAUTHORIZED);
    String disabledHtml = disabledBody.toString();
    assertTrue(disabledHtml.contains(expectedErrorDiv));
    assertEquals(
        wrongPassHtml.replace("value=\"alice\"", "value=\"\""),
        disabledHtml.replace("value=\"locked\"", "value=\"\""));
  }

  @Test
  void formLoginPreservesPasswordWhitespaceAndRedirectsAndRotatesExistingSession()
      throws Exception {
    String passwordWithSpaces = "  My Spaced Pass!  ";
    HopUser activeUser =
        new HopUser("alice", PasswordHasher.hash(passwordWithSpaces), List.of("user"));
    HopUserStore.initializeWithRepository(inMemoryRepository(activeUser));

    // 1. Existing session -> changeSessionId() MUST run before storing principal
    HttpSession existingSession = mock(HttpSession.class);
    when(request.getSession(false)).thenReturn(existingSession);
    setupLoginPost(request, "alice", passwordWithSpaces, "/ui-dark");

    filter.doFilter(request, response, chain);

    InOrder order = inOrder(request, existingSession, response);
    order.verify(request).changeSessionId();
    order
        .verify(existingSession)
        .setAttribute(
            eq(HopBasicAuthFilter.SESSION_PRINCIPAL), any(HopAuthenticatedPrincipal.class));
    order.verify(response).sendRedirect("/ui-dark");
    verify(request, never()).getSession(true);
    verify(existingSession).removeAttribute(HopBasicAuthFilter.SESSION_FORCE_REAUTH);
    verify(existingSession).removeAttribute(HopBasicAuthFilter.SESSION_REJECT_AUTH);

    // 2. No prior session -> new session created, no changeSessionId(), unsafe redirect sanitized
    HttpServletRequest reqNew = mock(HttpServletRequest.class);
    HttpServletResponse respNew = mock(HttpServletResponse.class);
    HttpSession createdSession = mock(HttpSession.class);
    when(reqNew.getSession(false)).thenReturn(null);
    when(reqNew.getSession(true)).thenReturn(createdSession);
    setupLoginPost(reqNew, "alice", passwordWithSpaces, "https://evil.example/steal");

    filter.doFilter(reqNew, respNew, chain);

    verify(reqNew, never()).changeSessionId();
    verify(reqNew).getSession(true);
    verify(createdSession)
        .setAttribute(
            eq(HopBasicAuthFilter.SESSION_PRINCIPAL), any(HopAuthenticatedPrincipal.class));
    verify(respNew).sendRedirect("/ui");
  }

  @Test
  void databaseUnavailableReturns503SanitizedAndNeverFallsBackToFileStore() throws Exception {
    String leakedDetail = "jdbc:postgresql://db-internal:5432/hop?password=topsecret";
    IHopUserRepository failingRepo =
        new IHopUserRepository() {
          @Override
          public void reload() {}

          @Override
          public List<HopUser> listUsers() {
            return List.of();
          }

          @Override
          public boolean isEmpty() {
            return false;
          }

          @Override
          public Optional<HopUser> findByUsername(String username) {
            throw new AppDbException("Connection failed to " + leakedDetail + " [SQLState=08001]");
          }

          @Override
          public HopUser saveUser(HopUser user) {
            return user;
          }

          @Override
          public void replaceAllUsers(List<HopUser> users) {}

          @Override
          public boolean deleteUser(String username) {
            return false;
          }
        };
    HopUserStore.initializeWithRepository(failingRepo);

    // 1. Form login POST -> 503 with generic user message, no fallback to FILE repository
    setupLoginPost(request, "alice", "SecretPass!", "/ui");
    filter.doFilter(request, response, chain);
    verify(response).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
    String formHtml = responseBody.toString();
    assertTrue(
        formHtml.contains(
            "Authentication service is temporarily unavailable. Please try again later."));
    assertFalse(formHtml.contains("db-internal"));
    assertFalse(formHtml.contains("08001"));
    assertFalse(formHtml.contains("topsecret"));
    assertSame(failingRepo, HopUserStore.getInstance().getRepository());

    // 2. Authorization: Basic header on API endpoint -> 503 JSON, no fallback
    HttpServletRequest apiReq = mock(HttpServletRequest.class);
    HttpServletResponse apiResp = mock(HttpServletResponse.class);
    StringWriter apiBody = new StringWriter();
    when(apiResp.getWriter()).thenReturn(new PrintWriter(apiBody));
    when(apiReq.getContextPath()).thenReturn("");
    when(apiReq.getRequestURI()).thenReturn("/api/auth/register");
    when(apiReq.getMethod()).thenReturn("POST");
    when(apiReq.getHeader("Accept")).thenReturn("*/*");
    String basicHeader =
        "Basic "
            + java.util.Base64.getEncoder()
                .encodeToString(
                    "alice:SecretPass!".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    when(apiReq.getHeader("Authorization")).thenReturn(basicHeader);

    filter.doFilter(apiReq, apiResp, chain);
    verify(chain, never()).doFilter(eq(apiReq), any());
    verify(apiResp).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
    verify(apiResp).setContentType("application/json; charset=UTF-8");
    String apiOut = apiBody.toString();
    assertTrue(apiOut.contains("temporarily unavailable"));
    assertFalse(apiOut.contains("db-internal"));
    assertFalse(apiOut.contains("08001"));
    assertSame(failingRepo, HopUserStore.getInstance().getRepository());
  }

  @Test
  void loginPostHonorsCrossSitePolicy() throws Exception {
    HopUser activeUser = new HopUser("alice", PasswordHasher.hash("SecretPass!"), List.of("user"));
    HopUserStore.initializeWithRepository(inMemoryRepository(activeUser));

    // Default same-site rejects cross-site
    setupLoginPost(request, "alice", "SecretPass!", "/ui");
    when(request.getHeaders("Sec-Fetch-Site"))
        .thenReturn(Collections.enumeration(List.of("cross-site")));
    filter.doFilter(request, response, chain);
    verify(response).setStatus(HttpServletResponse.SC_FORBIDDEN);
    verify(response, never()).sendRedirect(anyString());

    // Strict same-origin rejects same-site, allows same-origin
    System.setProperty(CrossSitePolicy.CONFIG_KEY, "same-origin");
    HttpServletRequest reqSameSite = mock(HttpServletRequest.class);
    HttpServletResponse respSameSite = mock(HttpServletResponse.class);
    when(respSameSite.getWriter()).thenReturn(new PrintWriter(new StringWriter()));
    setupLoginPost(reqSameSite, "alice", "SecretPass!", "/ui");
    when(reqSameSite.getHeaders("Sec-Fetch-Site"))
        .thenReturn(Collections.enumeration(List.of("same-site")));
    filter.doFilter(reqSameSite, respSameSite, chain);
    verify(respSameSite).setStatus(HttpServletResponse.SC_FORBIDDEN);

    HttpServletRequest reqSameOrigin = mock(HttpServletRequest.class);
    HttpServletResponse respSameOrigin = mock(HttpServletResponse.class);
    HttpSession createdSession = mock(HttpSession.class);
    when(reqSameOrigin.getSession(true)).thenReturn(createdSession);
    setupLoginPost(reqSameOrigin, "alice", "SecretPass!", "/ui");
    when(reqSameOrigin.getHeaders("Sec-Fetch-Site"))
        .thenReturn(Collections.enumeration(List.of("same-origin")));
    filter.doFilter(reqSameOrigin, respSameOrigin, chain);
    verify(respSameOrigin).sendRedirect("/ui");
  }

  @Test
  void logoutQueryParamShowsNoticeOnlyForExactOne() throws Exception {
    // ?logout=1 shows notice
    when(request.getRequestURI()).thenReturn("/login");
    when(request.getMethod()).thenReturn("GET");
    when(request.getParameter("logout")).thenReturn("1");
    filter.doFilter(request, response, chain);
    verify(response).setStatus(HttpServletResponse.SC_OK);
    assertTrue(responseBody.toString().contains("You have been signed out."));

    // No logout param -> no notice
    HttpServletRequest reqPlain = mock(HttpServletRequest.class);
    HttpServletResponse respPlain = mock(HttpServletResponse.class);
    StringWriter plainBody = new StringWriter();
    when(respPlain.getWriter()).thenReturn(new PrintWriter(plainBody));
    when(reqPlain.getContextPath()).thenReturn("");
    when(reqPlain.getRequestURI()).thenReturn("/login");
    when(reqPlain.getMethod()).thenReturn("GET");
    when(reqPlain.getParameter("logout")).thenReturn(null);
    filter.doFilter(reqPlain, respPlain, chain);
    assertFalse(plainBody.toString().contains("You have been signed out."));

    // ?logout=true -> no notice
    HttpServletRequest reqTrue = mock(HttpServletRequest.class);
    HttpServletResponse respTrue = mock(HttpServletResponse.class);
    StringWriter trueBody = new StringWriter();
    when(respTrue.getWriter()).thenReturn(new PrintWriter(trueBody));
    when(reqTrue.getContextPath()).thenReturn("");
    when(reqTrue.getRequestURI()).thenReturn("/login");
    when(reqTrue.getMethod()).thenReturn("GET");
    when(reqTrue.getParameter("logout")).thenReturn("true");
    filter.doFilter(reqTrue, respTrue, chain);
    assertFalse(trueBody.toString().contains("You have been signed out."));
  }

  @Test
  void apiRequestsReturn401EvenWithWildcardOrMissingAcceptWhileBrowserRedirects() throws Exception {
    // 1. BASIC mode API paths -> 401 (no redirect) for Accept: */* and missing Accept
    for (String apiPath : new String[] {"/api/auth/register", "/hop/api/v1/plugins"}) {
      for (String accept : new String[] {"*/*", null}) {
        HttpServletRequest apiReq = mock(HttpServletRequest.class);
        HttpServletResponse apiResp = mock(HttpServletResponse.class);
        when(apiResp.getWriter()).thenReturn(new PrintWriter(new StringWriter()));
        when(apiReq.getContextPath()).thenReturn("");
        when(apiReq.getRequestURI()).thenReturn(apiPath);
        when(apiReq.getMethod()).thenReturn("POST");
        when(apiReq.getHeader("Accept")).thenReturn(accept);

        filter.doFilter(apiReq, apiResp, chain);

        verify(apiResp).setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        verify(apiResp, never()).sendRedirect(anyString());
      }
    }

    // 2. BASIC mode browser navigation -> redirects to /login
    HttpServletRequest uiReq = mock(HttpServletRequest.class);
    HttpServletResponse uiResp = mock(HttpServletResponse.class);
    when(uiReq.getContextPath()).thenReturn("");
    when(uiReq.getRequestURI()).thenReturn("/ui");
    when(uiReq.getMethod()).thenReturn("GET");
    when(uiReq.getHeader("Accept")).thenReturn("text/html,*/*");
    filter.doFilter(uiReq, uiResp, chain);
    verify(uiResp).sendRedirect("/login?redirect=%2Fui");

    // 3. OIDC mode compatibility: API paths return 401 Bearer; /ui redirects to /login
    HopSecurityConfig oidcConfig = new HopSecurityConfig();
    oidcConfig.setAuthMode(HopSecurityConfig.AuthMode.OAUTH2);
    HopSecurityConfig.save(oidcConfig);
    HopOidcAuthFilter oidcFilter = new HopOidcAuthFilter();

    for (String apiPath : new String[] {"/api/auth/register", "/hop/api/v1/metadata"}) {
      HttpServletRequest apiReq = mock(HttpServletRequest.class);
      HttpServletResponse apiResp = mock(HttpServletResponse.class);
      when(apiResp.getWriter()).thenReturn(new PrintWriter(new StringWriter()));
      when(apiReq.getContextPath()).thenReturn("");
      when(apiReq.getRequestURI()).thenReturn(apiPath);
      when(apiReq.getMethod()).thenReturn("GET");
      when(apiReq.getHeader("Accept")).thenReturn("*/*");

      oidcFilter.doFilter(apiReq, apiResp, chain);

      verify(apiResp).setStatus(HttpServletResponse.SC_UNAUTHORIZED);
      verify(apiResp, never()).sendRedirect(anyString());
    }

    HttpServletRequest oidcUiReq = mock(HttpServletRequest.class);
    HttpServletResponse oidcUiResp = mock(HttpServletResponse.class);
    when(oidcUiReq.getContextPath()).thenReturn("");
    when(oidcUiReq.getRequestURI()).thenReturn("/ui");
    when(oidcUiReq.getMethod()).thenReturn("GET");
    when(oidcUiReq.getHeader("Accept")).thenReturn("text/html,*/*");
    oidcFilter.doFilter(oidcUiReq, oidcUiResp, chain);
    verify(oidcUiResp).sendRedirect("/login?redirect=%2Fui");
  }

  private static void setupLoginPost(
      HttpServletRequest req, String username, String password, String redirect) {
    when(req.getContextPath()).thenReturn("");
    when(req.getRequestURI()).thenReturn("/login");
    when(req.getMethod()).thenReturn("POST");
    when(req.getParameter("username")).thenReturn(username);
    when(req.getParameter("password")).thenReturn(password);
    when(req.getParameter("redirect")).thenReturn(redirect);
  }

  private static IHopUserRepository countingRepository(AtomicInteger findCalls) {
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
        findCalls.incrementAndGet();
        return Optional.empty();
      }

      @Override
      public HopUser saveUser(HopUser user) {
        return user;
      }

      @Override
      public void replaceAllUsers(List<HopUser> users) {}

      @Override
      public boolean deleteUser(String username) {
        return false;
      }
    };
  }

  private static IHopUserRepository inMemoryRepository(HopUser... initialUsers) {
    List<HopUser> users = new CopyOnWriteArrayList<>(List.of(initialUsers));
    return new IHopUserRepository() {
      @Override
      public void reload() {}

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
        if (username == null || username.isBlank()) {
          return Optional.empty();
        }
        String key = username.trim();
        return users.stream()
            .filter(u -> u.getUsername() != null && u.getUsername().equalsIgnoreCase(key))
            .findFirst();
      }

      @Override
      public HopUser saveUser(HopUser user) {
        users.add(user);
        return user;
      }

      @Override
      public void replaceAllUsers(List<HopUser> next) {
        users.clear();
        users.addAll(next);
      }

      @Override
      public boolean deleteUser(String username) {
        return false;
      }
    };
  }
}
