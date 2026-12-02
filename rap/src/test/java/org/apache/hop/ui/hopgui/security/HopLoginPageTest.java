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
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class HopLoginPageTest {

  @Test
  void renderIncludesDataGearBrandingWelcomeAndNoMarketingFooterOrSignup() {
    String html = HopLoginPage.render("", "Welcome to our team portal.", null, "/ui", "alice");
    assertTrue(html.contains("<title>Data Gear ETL Tool</title>"));
    assertTrue(html.contains("<h1>Data Gear ETL Tool</h1>"));
    assertTrue(html.contains("Welcome to our team portal."));
    assertTrue(html.contains("name=\"username\""));
    assertTrue(html.contains("value=\"alice\""));
    assertTrue(html.contains("/login/logo.svg"));
    assertTrue(html.contains("/login/login.css"));
    assertFalse(html.contains("Apache Hop Web"));
    assertFalse(html.contains("Powered by"));
    assertFalse(html.contains("hop.apache.org"));
    assertFalse(html.contains("/register"));
    assertFalse(html.contains("<div class=\"notice\""));
  }

  @Test
  void renderIncludesLogoutNoticeAndLoadingScriptMarkup() throws Exception {
    String html =
        HopLoginPage.render("", null, HopLoginPage.LOGOUT_NOTICE_MESSAGE, null, "/ui", null);
    assertTrue(
        html.contains("<div class=\"notice\" role=\"status\">You have been signed out.</div>"));
    assertTrue(html.contains("id=\"hop-login-form\""));
    assertTrue(html.contains("id=\"login-submit\""));
    assertTrue(html.contains("class=\"btn-spinner\""));
    assertTrue(html.contains("Signing in..."));
    assertTrue(html.contains("pageshow"));
    assertTrue(html.contains("id=\"login-client-error\""));

    String css = HopLoginPage.loadCss();
    assertTrue(css.contains(".notice"));
    assertTrue(css.contains(".btn-spinner"));
    assertTrue(css.contains(".btn-primary.is-loading"));
  }

  @Test
  void escapeAndOpenRedirectBlocked() {
    assertTrue(HopLoginPage.escapeHtml("<x>").contains("&lt;"));
    String escapedNotice =
        HopLoginPage.render("", null, "<script>alert(1)</script>", null, "/ui", null);
    assertFalse(escapedNotice.contains("<script>alert(1)</script>"));
    assertTrue(escapedNotice.contains("&lt;script&gt;alert(1)&lt;/script&gt;"));
    assertTrue(HopLoginPage.sanitizeRedirect("https://evil.example/", "").endsWith("/ui"));
    assertEquals("/ui-dark", HopLoginPage.sanitizeRedirect("/ui-dark", ""));
  }

  @Test
  void loginAssetAndApiPathDetection() {
    assertTrue(HopLoginPage.isLoginAssetPath("/login"));
    assertTrue(HopLoginPage.isLoginAssetPath("/login/login.css"));
    assertFalse(HopLoginPage.isLoginAssetPath("/ui"));

    assertTrue(HopLoginPage.isApiPath("/api/auth/register"));
    assertTrue(HopLoginPage.isApiPath("/hop/api/v1/plugins"));
    assertTrue(HopLoginPage.isApiPath("/hop/api/v1/execute/sync"));
    assertFalse(HopLoginPage.isApiPath("/ui"));
    assertFalse(HopLoginPage.isApiPath("/hop/status"));
    assertFalse(HopLoginPage.isApiPath("/login"));
  }
}
