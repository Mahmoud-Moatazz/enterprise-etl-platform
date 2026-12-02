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

package org.apache.hop.ui.hopgui;

import jakarta.servlet.ServletContextEvent;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.logging.Logger;
import org.apache.hop.core.HopEnvironment;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.logging.LogChannel;
import org.apache.hop.core.security.HopSecurity;
import org.apache.hop.core.security.HopSecurityBootstrap;
import org.apache.hop.history.AuditManager;
import org.apache.hop.ui.hopgui.security.db.AppDbLifecycleManager;
import org.apache.hop.www.HopServerPluginPermissions;
import org.eclipse.rap.rwt.engine.RWTServletContextListener;

public class HopWebServletContextListener extends RWTServletContextListener {
  private static final Logger logger =
      Logger.getLogger(HopWebServletContextListener.class.getName());

  @FunctionalInterface
  public interface HopInitAction {
    void run() throws HopException;
  }

  private final AppDbLifecycleManager appDbLifecycle;
  private final HopInitAction hopInitAction;
  private final Consumer<ServletContextEvent> rwtInitAction;

  public HopWebServletContextListener() {
    this.appDbLifecycle = new AppDbLifecycleManager();
    this.hopInitAction =
        () -> {
          HopEnvironment.init();
          HopGuiEnvironment.init();
          System.out.println("First init");
        };
    this.rwtInitAction = super::contextInitialized;
  }

  /**
   * Creates a context listener with injectable lifecycle and initialization actions for testing.
   */
  public HopWebServletContextListener(
      AppDbLifecycleManager appDbLifecycle,
      HopInitAction hopInitAction,
      Consumer<ServletContextEvent> rwtInitAction) {
    this.appDbLifecycle = Objects.requireNonNull(appDbLifecycle, "appDbLifecycle");
    this.hopInitAction = Objects.requireNonNull(hopInitAction, "hopInitAction");
    this.rwtInitAction = Objects.requireNonNull(rwtInitAction, "rwtInitAction");
  }

  @Override
  public void contextInitialized(ServletContextEvent event) {
    /*
     *  The following lines are from HopGui.main
     *  because they are application-wide context.
     */
    HopException hopInitFailure = null;
    try {
      hopInitAction.run();
    } catch (HopException e) {
      hopInitFailure = e;
    }

    appDbLifecycle.start(hopInitFailure == null);

    if (!appDbLifecycle.isDatabaseMode()) {
      if (hopInitFailure != null) {
        hopInitFailure.printStackTrace();
      }
      // Apply HOP_WEB_SECURITY_MODE / bootstrap BASIC users before any request
      HopSecurityBootstrap.runOnce();
    }

    try {
      // Register plugin /hop/* permissions before the first request so RBAC does not 403 them
      // while HopServerServlet is still lazy-initialized.
      HopServerPluginPermissions.registerLoadedPlugins(LogChannel.GENERAL);
      // Use per-user audit folders in Hop Web when the user is authenticated
      AuditManager.setSessionAuditManagerProvider(new HopWebAuditManagerProvider());
      // Session-aware RBAC: menus/toolbars consult HopSecurity for the UISession principal
      HopSecurity.setProvider(new RapSecurityContextProvider());
      rwtInitAction.accept(event);
    } catch (RuntimeException | Error t) {
      appDbLifecycle.stopQuietly();
      throw t;
    }
  }

  @Override
  public void contextDestroyed(ServletContextEvent event) {
    try {
      super.contextDestroyed(event);
    } finally {
      appDbLifecycle.stopQuietly();
    }
    // Kill all remaining things in this VM!
    System.exit(0);
  }
}
