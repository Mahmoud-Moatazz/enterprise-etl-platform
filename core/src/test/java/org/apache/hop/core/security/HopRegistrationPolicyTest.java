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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.hop.core.json.HopJson;
import org.apache.hop.core.security.HopSecurityConfig.RegistrationPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link HopSecurityConfig#resolveRegistrationPolicy()} and policy parsing. */
class HopRegistrationPolicyTest {

  @AfterEach
  void clearOverride() {
    System.clearProperty(HopSecurityConfig.ENV_REGISTRATION_POLICY);
  }

  @Test
  void defaultsToDisabled() {
    HopSecurityConfig config = new HopSecurityConfig();
    assertEquals(RegistrationPolicy.DISABLED, config.resolveRegistrationPolicy());
  }

  @Test
  void parsesValidPoliciesCaseInsensitivelyAndFailsClosedOnInvalid() {
    assertEquals(RegistrationPolicy.DISABLED, RegistrationPolicy.parse(null));
    assertEquals(RegistrationPolicy.DISABLED, RegistrationPolicy.parse(""));
    assertEquals(RegistrationPolicy.DISABLED, RegistrationPolicy.parse("   "));
    assertEquals(RegistrationPolicy.DISABLED, RegistrationPolicy.parse("disabled"));
    assertEquals(RegistrationPolicy.ADMIN_ONLY, RegistrationPolicy.parse("ADMIN_ONLY"));
    assertEquals(RegistrationPolicy.ADMIN_ONLY, RegistrationPolicy.parse("  admin_only  "));

    for (String bad : new String[] {"PUBLIC", "OPEN", "SELF_SERVICE", "true", "invalid"}) {
      assertThrows(IllegalArgumentException.class, () -> RegistrationPolicy.parse(bad));
    }
  }

  @Test
  void invalidConfigFieldAndInvalidOverrideFailClosedToDisabled() {
    HopSecurityConfig config = new HopSecurityConfig();
    config.setRegistrationPolicy("OPEN");
    assertEquals(RegistrationPolicy.DISABLED, config.resolveRegistrationPolicy());

    config.setRegistrationPolicy("ADMIN_ONLY");
    assertEquals(RegistrationPolicy.ADMIN_ONLY, config.resolveRegistrationPolicy());

    System.setProperty(HopSecurityConfig.ENV_REGISTRATION_POLICY, "EVERYONE");
    assertEquals(RegistrationPolicy.DISABLED, config.resolveRegistrationPolicy());
  }

  @Test
  void explicitSystemPropertyOverridesConfigWhileBlankPropertyDoesNotShadow() {
    HopSecurityConfig config = new HopSecurityConfig();
    config.setRegistrationPolicy("ADMIN_ONLY");

    System.setProperty(HopSecurityConfig.ENV_REGISTRATION_POLICY, "");
    assertEquals(RegistrationPolicy.ADMIN_ONLY, config.resolveRegistrationPolicy());

    System.setProperty(HopSecurityConfig.ENV_REGISTRATION_POLICY, "   ");
    assertEquals(RegistrationPolicy.ADMIN_ONLY, config.resolveRegistrationPolicy());

    System.setProperty(HopSecurityConfig.ENV_REGISTRATION_POLICY, "DISABLED");
    assertEquals(RegistrationPolicy.DISABLED, config.resolveRegistrationPolicy());

    config.setRegistrationPolicy("DISABLED");
    System.setProperty(HopSecurityConfig.ENV_REGISTRATION_POLICY, "ADMIN_ONLY");
    assertEquals(RegistrationPolicy.ADMIN_ONLY, config.resolveRegistrationPolicy());
  }

  @Test
  void jsonRoundTripAndMissingFieldDefaultSafely() throws Exception {
    ObjectMapper mapper = HopJson.newMapper();

    HopSecurityConfig legacy = mapper.readValue("{\"mode\":\"BASIC\"}", HopSecurityConfig.class);
    assertEquals(RegistrationPolicy.DISABLED, legacy.resolveRegistrationPolicy());

    HopSecurityConfig adminOnly = new HopSecurityConfig();
    adminOnly.setRegistrationPolicy(RegistrationPolicy.ADMIN_ONLY.name());
    String json = mapper.writeValueAsString(adminOnly);
    HopSecurityConfig deserialized = mapper.readValue(json, HopSecurityConfig.class);
    assertEquals(RegistrationPolicy.ADMIN_ONLY, deserialized.resolveRegistrationPolicy());
  }
}
