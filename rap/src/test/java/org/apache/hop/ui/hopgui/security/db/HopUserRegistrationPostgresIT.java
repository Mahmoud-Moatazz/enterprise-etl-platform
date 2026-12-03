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

package org.apache.hop.ui.hopgui.security.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.sql.Connection;
import java.sql.Statement;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import org.apache.hop.core.json.HopJson;
import org.apache.hop.core.security.HopRole;
import org.apache.hop.core.security.HopSecurityBootstrapTestSupport;
import org.apache.hop.core.security.HopSecurityConfig;
import org.apache.hop.core.security.HopSecurityContext;
import org.apache.hop.core.security.HopUser;
import org.apache.hop.core.security.HopUserStore;
import org.apache.hop.core.security.Permission;
import org.apache.hop.ui.hopgui.security.HopBasicAuthFilter;
import org.apache.hop.ui.hopgui.security.HopUserRegistrationServlet;
import org.apache.hop.ui.hopgui.security.db.PostgresIntegrationSupport.PostgresBackend;
import org.apache.hop.ui.hopgui.security.db.PostgresIntegrationSupport.SchemaScope;
import org.apache.hop.www.CrossSiteRequestFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

/** Real PostgreSQL 17 integration tests for {@code POST /api/auth/register}. */
@Isolated
class HopUserRegistrationPostgresIT {

  private static final ObjectMapper JSON = HopJson.newMapper();

  private static PostgresBackend backend;

  @TempDir Path tempDir;

  private String previousConfigFolder;

  @BeforeAll
  static void initBackend() {
    backend = PostgresIntegrationSupport.acquireBackend();
  }

  @BeforeEach
  void setupState() {
    previousConfigFolder = System.getProperty("HOP_CONFIG_FOLDER");
    System.setProperty("HOP_CONFIG_FOLDER", tempDir.toAbsolutePath().toString());
    System.clearProperty(HopSecurityConfig.ENV_REGISTRATION_POLICY);
    HopUserStore.reset();
    HopSecurityConfig.clearCache();
    HopSecurityBootstrapTestSupport.resetBootstrap();
  }

  @AfterEach
  void cleanupState() {
    System.clearProperty(HopSecurityConfig.ENV_REGISTRATION_POLICY);
    HopUserStore.reset();
    HopSecurityConfig.clearCache();
    HopSecurityBootstrapTestSupport.resetBootstrap();
    if (previousConfigFolder == null) {
      System.clearProperty("HOP_CONFIG_FOLDER");
    } else {
      System.setProperty("HOP_CONFIG_FOLDER", previousConfigFolder);
    }
  }

  @Test
  void registrationEndToEndFlowAgainstPostgres() throws Exception {
    try (SchemaScope scope = backend.createIsolatedSchema();
        AppDbPool pool = scope.newInitializedPool()) {
      new AppDbSchemaManager(pool).ensureSchemaInitialized();
      JdbcHopUserRepository repo = new JdbcHopUserRepository(pool);
      HopUserStore store = HopUserStore.initializeWithRepository(repo);
      store.upsertUser("BootAdmin", "AdminPass1!", List.of(HopRole.ADMIN.getId()));

      HopSecurityConfig config = new HopSecurityConfig();
      config.setAuthMode(HopSecurityConfig.AuthMode.BASIC);
      config.setRegistrationPolicy(HopSecurityConfig.RegistrationPolicy.DISABLED.name());
      HopSecurityConfig.save(config);
      HopSecurityConfig.clearCache();

      CrossSiteRequestFilter crossSite = new CrossSiteRequestFilter();
      crossSite.init(null);
      HopBasicAuthFilter basicAuth = new HopBasicAuthFilter();
      HopUserRegistrationServlet servlet = new HopUserRegistrationServlet();

      // 1. Unauthenticated -> 401
      TestResponse unauth =
          send(
              crossSite,
              basicAuth,
              servlet,
              null,
              "{\"username\":\"New.Dev@Corp\",\"password\":\"UserPass6\"}");
      assertEquals(HttpServletResponse.SC_UNAUTHORIZED, unauth.status);

      // 2. DISABLED rejects Admin -> 403
      String adminAuth = basicAuth("BootAdmin", "AdminPass1!");
      TestResponse disabled =
          send(
              crossSite,
              basicAuth,
              servlet,
              adminAuth,
              "{\"username\":\"New.Dev@Corp\",\"password\":\"UserPass6\"}");
      assertEquals(HttpServletResponse.SC_FORBIDDEN, disabled.status);

      // 3. ADMIN_ONLY enables Admin registration -> 201 exact minimal JSON
      config.setRegistrationPolicy(HopSecurityConfig.RegistrationPolicy.ADMIN_ONLY.name());
      HopSecurityConfig.save(config);
      HopSecurityConfig.clearCache();

      TestResponse createdResp =
          send(
              crossSite,
              basicAuth,
              servlet,
              adminAuth,
              "{\"username\":\"  New.Dev@Corp  \",\"password\":\"UserPass6\"}");
      assertEquals(HttpServletResponse.SC_CREATED, createdResp.status);
      JsonNode createdJson = JSON.readTree(createdResp.body.toString());
      assertEquals(2, createdJson.size());
      assertEquals("User created successfully.", createdJson.get("message").textValue());
      assertEquals("new.dev@corp", createdJson.get("username").textValue());
      assertFalse(createdJson.has("roles"));
      assertFalse(createdJson.has("enabled"));
      assertFalse(createdJson.has("passwordHash"));

      // 4. Case-insensitive duplicate -> 409
      TestResponse duplicate =
          send(
              crossSite,
              basicAuth,
              servlet,
              adminAuth,
              "{\"username\":\"NEW.DEV@CORP\",\"password\":\"OtherPass9\"}");
      assertEquals(HttpServletResponse.SC_CONFLICT, duplicate.status);

      // 5. New user authenticates via DB store, has ETL permissions, cannot register users (403)
      Optional<HopUser> loaded = store.authenticate("new.dev@corp", "UserPass6");
      assertTrue(loaded.isPresent());
      HopSecurityContext ctx = HopUserStore.toSecurityContext(loaded.get());
      assertTrue(ctx.allows(Permission.FILE_SAVE));
      assertTrue(ctx.allows(Permission.RUN_EXECUTE));
      assertFalse(ctx.allows(Permission.SECURITY_MANAGE));

      TestResponse userForbidden =
          send(
              crossSite,
              basicAuth,
              servlet,
              basicAuth("new.dev@corp", "UserPass6"),
              "{\"username\":\"thirduser\",\"password\":\"ThirdPass6\"}");
      assertEquals(HttpServletResponse.SC_FORBIDDEN, userForbidden.status);

      // 6. Non-BASIC mode rejects -> 403
      config.setAuthMode(HopSecurityConfig.AuthMode.EXTERNAL);
      HopSecurityConfig.save(config);
      HopSecurityConfig.clearCache();
      TestResponse extForbidden =
          send(
              crossSite,
              basicAuth,
              servlet,
              adminAuth,
              "{\"username\":\"extuser\",\"password\":\"ExtPass6\"}");
      assertEquals(HttpServletResponse.SC_FORBIDDEN, extForbidden.status);

      // 7. DB failure (DROP TABLE) in BASIC mode returns sanitized 503
      config.setAuthMode(HopSecurityConfig.AuthMode.BASIC);
      HopSecurityConfig.save(config);
      HopSecurityConfig.clearCache();
      try (Connection conn = scope.openSchemaConnection();
          Statement st = conn.createStatement()) {
        st.execute("DROP TABLE " + scope.qualifiedUsersTable());
      }
      TestResponse dbUnavailable =
          send(
              crossSite,
              basicAuth,
              servlet,
              adminAuth,
              "{\"username\":\"afterdrop\",\"password\":\"Secret123\"}");
      assertEquals(HttpServletResponse.SC_SERVICE_UNAVAILABLE, dbUnavailable.status);
      assertFalse(dbUnavailable.body.toString().contains("postgresql"));
      assertFalse(dbUnavailable.body.toString().contains(backend.password));
    }
  }

  private static String basicAuth(String user, String pass) {
    return "Basic "
        + Base64.getEncoder().encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
  }

  private static TestResponse send(
      CrossSiteRequestFilter crossSite,
      HopBasicAuthFilter basicAuth,
      HopUserRegistrationServlet servlet,
      String authHeader,
      String jsonBody)
      throws Exception {
    HttpServletRequest req = mock(HttpServletRequest.class);
    when(req.getMethod()).thenReturn("POST");
    when(req.getContextPath()).thenReturn("");
    when(req.getRequestURI()).thenReturn("/api/auth/register");
    when(req.getScheme()).thenReturn("http");
    when(req.getServerName()).thenReturn("localhost");
    when(req.getServerPort()).thenReturn(8080);
    when(req.getContentType()).thenReturn("application/json; charset=UTF-8");
    byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
    when(req.getContentLengthLong()).thenReturn((long) bytes.length);
    when(req.getInputStream()).thenReturn(new ByteInput(bytes));
    HttpSession session = mock(HttpSession.class);
    when(req.getSession(true)).thenReturn(session);
    if (authHeader != null) {
      when(req.getHeader("Authorization")).thenReturn(authHeader);
    }

    TestResponse resp = new TestResponse();
    FilterChain leaf = (r, s) -> servlet.service((HttpServletRequest) r, (HttpServletResponse) s);
    FilterChain authChain = (r, s) -> basicAuth.doFilter(r, s, leaf);
    crossSite.doFilter(req, resp.response, authChain);
    return resp;
  }

  private static final class TestResponse {
    final HttpServletResponse response = mock(HttpServletResponse.class);
    final StringWriter body = new StringWriter();
    int status;

    TestResponse() throws IOException {
      when(response.getWriter()).thenReturn(new PrintWriter(body, true));
      org.mockito.Mockito.doAnswer(
              inv -> {
                status = inv.getArgument(0, Integer.class);
                return null;
              })
          .when(response)
          .setStatus(org.mockito.ArgumentMatchers.anyInt());
    }
  }

  private static final class ByteInput extends ServletInputStream {
    private final ByteArrayInputStream delegate;

    ByteInput(byte[] bytes) {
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
