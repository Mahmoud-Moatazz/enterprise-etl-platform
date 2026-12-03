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

package org.apache.hop.core.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.hop.core.gui.plugin.action.GuiActionType;
import org.apache.hop.core.security.repository.DuplicateUserException;
import org.apache.hop.core.security.repository.IHopUserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class HopSecurityContextTest {

  @AfterEach
  void resetProvider() {
    HopSecurity.reset();
    HopUserStore.reset();
  }

  @Test
  void unrestrictedAllowsEverything() {
    HopSecurityContext ctx = HopSecurityContext.unrestricted();
    assertTrue(ctx.isUnrestricted());
    assertFalse(ctx.isAuthenticated());
    for (Permission permission : Permission.values()) {
      assertTrue(ctx.allows(permission), "unrestricted should allow " + permission);
    }
  }

  @Test
  void adminHasAllPermissions() {
    HopSecurityContext ctx = HopSecurityContext.forUser("alice", Set.of(HopRole.ADMIN));
    assertTrue(ctx.isAuthenticated());
    assertEquals("alice", ctx.getUsername());
    assertTrue(ctx.getRoleIds().contains("admin"));
    for (Permission permission : Permission.values()) {
      assertTrue(ctx.allows(permission), "admin should allow " + permission);
    }
  }

  @Test
  void userCanCrudAndExecuteButNotManageSecurity() {
    HopSecurityContext ctx = HopSecurityContext.forUser("bob", Set.of(HopRole.USER));
    assertTrue(ctx.allows(Permission.FILE_SAVE));
    assertTrue(ctx.allows(Permission.RUN_EXECUTE));
    assertTrue(ctx.allows(Permission.METADATA_WRITE));
    assertTrue(ctx.allows(Permission.EXPLORER_WRITE));
    assertFalse(ctx.allows(Permission.SECURITY_MANAGE));
    assertFalse(ctx.allows(Permission.CONFIG_SYSTEM));
    assertFalse(ctx.allows(Permission.PLUGIN_MANAGE));
  }

  @Test
  void operatorCanExecuteButNotSaveOrEdit() {
    HopSecurityContext ctx = HopSecurityContext.forUser("ops", Set.of(HopRole.OPERATOR));
    assertTrue(ctx.allows(Permission.FILE_VIEW));
    assertTrue(ctx.allows(Permission.RUN_EXECUTE));
    assertTrue(ctx.allows(Permission.RUN_STOP));
    assertTrue(ctx.allows(Permission.METADATA_READ));
    assertFalse(ctx.allows(Permission.FILE_SAVE));
    assertFalse(ctx.allows(Permission.FILE_EDIT));
    assertFalse(ctx.allows(Permission.FILE_CREATE));
    assertFalse(ctx.allows(Permission.FILE_DELETE));
    assertFalse(ctx.allows(Permission.METADATA_WRITE));
    assertFalse(ctx.allows(Permission.EXPLORER_WRITE));
    assertFalse(ctx.allows(Permission.PLUGIN_MANAGE));
  }

  @Test
  void readOnlyCanOnlyView() {
    HopSecurityContext ctx = HopSecurityContext.forUser("viewer", Set.of(HopRole.READ_ONLY));
    assertTrue(ctx.allows(Permission.FILE_VIEW));
    assertTrue(ctx.allows(Permission.METADATA_READ));
    assertTrue(ctx.allows(Permission.CONFIG_GUI));
    assertFalse(ctx.allows(Permission.RUN_EXECUTE));
    assertFalse(ctx.allows(Permission.FILE_SAVE));
    assertFalse(ctx.allows(Permission.FILE_EDIT));
    assertFalse(ctx.allows(Permission.FILE_EXPORT));
    assertFalse(ctx.allows(Permission.PLUGIN_MANAGE));
  }

  @Test
  void onlyAdminMayManagePlugins() {
    assertTrue(
        HopSecurityContext.forUser("a", Set.of(HopRole.ADMIN)).allows(Permission.PLUGIN_MANAGE));
    assertFalse(
        HopSecurityContext.forUser("u", Set.of(HopRole.USER)).allows(Permission.PLUGIN_MANAGE));
    assertFalse(
        HopSecurityContext.forUser("o", Set.of(HopRole.OPERATOR)).allows(Permission.PLUGIN_MANAGE));
    assertFalse(
        HopSecurityContext.forUser("r", Set.of(HopRole.READ_ONLY))
            .allows(Permission.PLUGIN_MANAGE));
    assertTrue(HopSecurityContext.unrestricted().allows(Permission.PLUGIN_MANAGE));
  }

  @Test
  void roleUnionCombinesPermissions() {
    HopSecurityContext ctx =
        HopSecurityContext.forUser("multi", EnumSet.of(HopRole.OPERATOR, HopRole.READ_ONLY));
    // Operator already supersets read-only for view; still no save
    assertTrue(ctx.allows(Permission.RUN_EXECUTE));
    assertFalse(ctx.allows(Permission.FILE_SAVE));
    assertEquals(2, ctx.getRoleIds().size());
  }

  @Test
  void resolverMapsContainerRoles() {
    HopSecurityContext admin = HopSecurityContextResolver.resolve("admin1", List.of("hop-admin"));
    assertTrue(admin.allows(Permission.SECURITY_MANAGE));

    HopSecurityContext user = HopSecurityContextResolver.resolve("u1", List.of("apachehop"));
    assertTrue(user.allows(Permission.FILE_SAVE));
    assertFalse(user.allows(Permission.SECURITY_MANAGE));

    HopSecurityContext operator = HopSecurityContextResolver.resolve("o1", List.of("hop-operator"));
    assertTrue(operator.allows(Permission.RUN_EXECUTE));
    assertFalse(operator.allows(Permission.FILE_SAVE));

    HopSecurityContext readonly = HopSecurityContextResolver.resolve("r1", List.of("hop-readonly"));
    assertTrue(readonly.allows(Permission.FILE_VIEW));
    assertFalse(readonly.allows(Permission.RUN_EXECUTE));
  }

  @Test
  void resolverDefaultsAuthenticatedWithoutKnownRoleToUser() {
    HopSecurityContext ctx =
        HopSecurityContextResolver.resolve("legacy", List.of("some-custom-role"));
    assertTrue(ctx.allows(Permission.FILE_SAVE));
    assertFalse(ctx.allows(Permission.SECURITY_MANAGE));
  }

  @Test
  void resolverUnauthenticatedIsUnrestricted() {
    HopSecurityContext ctx = HopSecurityContextResolver.resolve(null, List.of());
    assertTrue(ctx.isUnrestricted());
    assertTrue(
        HopSecurityContextResolver.resolve("  ", (Collection<String>) null).isUnrestricted());
  }

  @Test
  void hopSecurityProviderIsConsulted() {
    HopSecurityContext readonly = HopSecurityContext.forUser("r", Set.of(HopRole.READ_ONLY));
    HopSecurity.setProvider(() -> readonly);
    assertFalse(HopSecurity.allows(Permission.FILE_SAVE));
    assertTrue(HopSecurity.allows(Permission.FILE_VIEW));
    assertFalse(HopSecurity.allowsCapability(CapabilityPermissionMapper.CAPABILITY_SAVE));
    assertTrue(HopSecurity.allowsCapability(CapabilityPermissionMapper.CAPABILITY_SELECT));
    HopSecurity.reset();
    assertTrue(HopSecurity.allows(Permission.FILE_SAVE));
  }

  @Test
  void capabilityMapperCoversRunAndEdit() {
    HopSecurityContext operator = HopSecurityContext.forUser("o", Set.of(HopRole.OPERATOR));
    assertTrue(
        CapabilityPermissionMapper.allows(operator, CapabilityPermissionMapper.CAPABILITY_START));
    assertFalse(
        CapabilityPermissionMapper.allows(operator, CapabilityPermissionMapper.CAPABILITY_SAVE));
    assertFalse(
        CapabilityPermissionMapper.allows(operator, CapabilityPermissionMapper.CAPABILITY_DELETE));
    // Unmapped capability is not gated
    assertTrue(CapabilityPermissionMapper.allows(operator, "Close"));
  }

  @Test
  void roleAliasesAreRecognized() {
    assertEquals(HopRole.ADMIN, HopRole.fromIdOrAlias("hop-admin"));
    assertEquals(HopRole.USER, HopRole.fromIdOrAlias("apachehop"));
    assertEquals(HopRole.OPERATOR, HopRole.fromIdOrAlias("operator"));
    assertEquals(HopRole.READ_ONLY, HopRole.fromIdOrAlias("read-only"));
    assertEquals(HopRole.READ_ONLY, HopRole.fromIdOrAlias("viewer"));
  }

  @Test
  void actionTypeMapping() {
    assertTrue(ActionPermissionMapper.allowsActionType(null));
    HopSecurityContext readonly = HopSecurityContext.forUser("r", Set.of(HopRole.READ_ONLY));
    HopSecurity.setProvider(() -> readonly);
    assertFalse(
        ActionPermissionMapper.allowsActionType(
            org.apache.hop.core.gui.plugin.action.GuiActionType.Create));
    assertFalse(
        ActionPermissionMapper.allowsActionType(
            org.apache.hop.core.gui.plugin.action.GuiActionType.Modify));
    assertTrue(
        ActionPermissionMapper.allowsActionType(
            org.apache.hop.core.gui.plugin.action.GuiActionType.Info));
    HopSecurity.reset();
  }

  @Test
  void methodNameMapping() {
    assertEquals(
        Optional.of(Permission.FILE_SAVE), ActionPermissionMapper.forMethodName("menuFileSave"));
    assertEquals(
        Optional.of(Permission.RUN_EXECUTE), ActionPermissionMapper.forMethodName("menuRunStart"));
    assertEquals(
        Optional.of(Permission.EXPLORER_WRITE), ActionPermissionMapper.forMethodName("deleteFile"));
    assertTrue(ActionPermissionMapper.forMethodName("unknownMethod").isEmpty());
  }

  @Test
  void customRoleMappingsFromConfig() {
    HopSecurityConfig config = new HopSecurityConfig();
    config.getRoleMappings().put("my-ops-role", "operator");
    HopSecurityContext ctx =
        HopSecurityContextResolver.resolve("ops", List.of("my-ops-role"), config);
    assertTrue(ctx.allows(Permission.RUN_EXECUTE));
    assertFalse(ctx.allows(Permission.FILE_SAVE));
  }

  @Test
  void userReceivesFullEtlAndPersonalPermissionsExcludingAdministrativeOnes() {
    HopSecurityContext user = HopSecurityContext.forUser("etluser", Set.of(HopRole.USER));

    Set<Permission> expectedAllowed =
        EnumSet.of(
            Permission.FILE_VIEW,
            Permission.FILE_CREATE,
            Permission.FILE_EDIT,
            Permission.FILE_SAVE,
            Permission.FILE_DELETE,
            Permission.FILE_EXPORT,
            Permission.RUN_EXECUTE,
            Permission.RUN_STOP,
            Permission.METADATA_READ,
            Permission.METADATA_WRITE,
            Permission.EXPLORER_WRITE,
            Permission.CONFIG_GUI);

    for (Permission permission : Permission.values()) {
      if (expectedAllowed.contains(permission)) {
        assertTrue(user.allows(permission), "USER should allow ETL permission " + permission);
      } else {
        assertFalse(
            user.allows(permission), "USER must not allow administrative permission " + permission);
      }
    }

    // Ordinary ETL capabilities across pipelines, workflows, explorer, and metadata
    for (String capability :
        List.of(
            CapabilityPermissionMapper.CAPABILITY_NEW,
            CapabilityPermissionMapper.CAPABILITY_SAVE,
            CapabilityPermissionMapper.CAPABILITY_SAVE_AS,
            CapabilityPermissionMapper.CAPABILITY_EXPORT_TO_SVG,
            CapabilityPermissionMapper.CAPABILITY_EXPORT_DIAGRAM,
            CapabilityPermissionMapper.CAPABILITY_START,
            CapabilityPermissionMapper.CAPABILITY_PREVIEW,
            CapabilityPermissionMapper.CAPABILITY_DEBUG,
            CapabilityPermissionMapper.CAPABILITY_STOP,
            CapabilityPermissionMapper.CAPABILITY_PAUSE,
            CapabilityPermissionMapper.CAPABILITY_COPY,
            CapabilityPermissionMapper.CAPABILITY_PASTE,
            CapabilityPermissionMapper.CAPABILITY_CUT,
            CapabilityPermissionMapper.CAPABILITY_DELETE,
            CapabilityPermissionMapper.CAPABILITY_SELECT,
            CapabilityPermissionMapper.CAPABILITY_HANDLE_METADATA)) {
      assertTrue(
          CapabilityPermissionMapper.allows(user, capability),
          "USER should be allowed capability " + capability);
    }

    // Ordinary GUI context actions and shortcuts
    HopSecurity.setProvider(() -> user);
    for (GuiActionType type : GuiActionType.values()) {
      assertTrue(ActionPermissionMapper.allowsActionType(type));
    }
    for (String method :
        List.of("menuFileSave", "menuRunStart", "menuRunStop", "deleteFile", "menuEditCopy")) {
      Optional<Permission> required = ActionPermissionMapper.forMethodName(method);
      assertTrue(required.map(user::allows).orElse(true), "Expected USER to allow " + method);
    }

    // Ordinary Hop Server ETL endpoints
    for (String readOrWriteEndpoint :
        List.of(
            "/hop/status",
            "/hop/addPipeline",
            "/hop/addWorkflow",
            "/hop/execPipeline",
            "/hop/execWorkflow",
            "/hop/stopPipeline",
            "/hop/stopWorkflow",
            "/hop/removePipeline",
            "/hop/removeWorkflow")) {
      Optional<Permission> required =
          HopServerEndpointPermissionMapper.requiredPermission(readOrWriteEndpoint);
      assertTrue(required.isPresent());
      assertTrue(user.allows(required.get()), "USER should allow " + readOrWriteEndpoint);
    }
    assertTrue(
        user.allows(
            HopServerEndpointPermissionMapper.requiredPermission("GET", "/hop/api/v1/metadata")
                .orElseThrow()));
    assertTrue(
        user.allows(
            HopServerEndpointPermissionMapper.requiredPermission("POST", "/hop/api/v1/metadata")
                .orElseThrow()));
    assertTrue(
        user.allows(
            HopServerEndpointPermissionMapper.requiredPermission("POST", "/hop/api/v1/execute")
                .orElseThrow()));
  }

  @Test
  void operatorAndReadOnlyPermissionsRemainUnchanged() {
    HopSecurityContext operator = HopSecurityContext.forUser("op", Set.of(HopRole.OPERATOR));
    assertEquals(
        EnumSet.of(
            Permission.FILE_VIEW,
            Permission.FILE_EXPORT,
            Permission.RUN_EXECUTE,
            Permission.RUN_STOP,
            Permission.METADATA_READ,
            Permission.CONFIG_GUI),
        operator.getPermissions());

    HopSecurityContext readOnly = HopSecurityContext.forUser("ro", Set.of(HopRole.READ_ONLY));
    assertEquals(
        EnumSet.of(Permission.FILE_VIEW, Permission.METADATA_READ, Permission.CONFIG_GUI),
        readOnly.getPermissions());
  }

  @Test
  void registeredUserReceivesUserPermissionsAndCannotManageSecurity() {
    List<HopUser> users = new CopyOnWriteArrayList<>();
    IHopUserRepository repo =
        new IHopUserRepository() {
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
            return users.stream()
                .filter(u -> u.getUsername().equalsIgnoreCase(username.trim()))
                .findFirst();
          }

          @Override
          public HopUser saveUser(HopUser user) {
            users.add(user);
            return user;
          }

          @Override
          public HopUser createUserIfAbsent(HopUser user) {
            if (findByUsername(user.getUsername()).isPresent()) {
              throw new DuplicateUserException("Username already exists.");
            }
            users.add(user);
            return user;
          }

          @Override
          public void replaceAllUsers(List<HopUser> newUsers) {}

          @Override
          public boolean deleteUser(String username) {
            return false;
          }
        };

    HopUserStore store = HopUserStore.initializeWithRepository(repo);
    HopUser created = store.registerUser("etl.dev", "Secret123");
    HopSecurityContext ctx = HopUserStore.toSecurityContext(created);

    assertTrue(ctx.isAuthenticated());
    assertFalse(ctx.isUnrestricted());
    assertTrue(ctx.allows(Permission.FILE_CREATE));
    assertTrue(ctx.allows(Permission.FILE_SAVE));
    assertTrue(ctx.allows(Permission.FILE_DELETE));
    assertTrue(ctx.allows(Permission.RUN_EXECUTE));
    assertTrue(ctx.allows(Permission.METADATA_WRITE));
    assertFalse(ctx.allows(Permission.SECURITY_MANAGE));
    assertFalse(ctx.allows(Permission.CONFIG_SYSTEM));
    assertFalse(ctx.allows(Permission.PLUGIN_MANAGE));
  }
}
