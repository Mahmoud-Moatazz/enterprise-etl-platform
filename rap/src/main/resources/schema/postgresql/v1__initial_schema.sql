--
-- Licensed to the Apache Software Foundation (ASF) under one or more
-- contributor license agreements.  See the NOTICE file distributed with
-- this work for additional information regarding copyright ownership.
-- The ASF licenses this file to You under the Apache License, Version 2.0
-- (the "License"); you may not use this file except in compliance with
-- the License.  You may obtain a copy of the License at
--
--       http://www.apache.org/licenses/LICENSE-2.0
--
-- Unless required by applicable law or agreed to in writing, software
-- distributed under the License is distributed on an "AS IS" BASIS,
-- WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
-- See the License for the specific language governing permissions and
-- limitations under the License.
--

CREATE TABLE hop_schema_version (
    version     INTEGER PRIMARY KEY,
    description VARCHAR(255) NOT NULL,
    applied_at  TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT chk_hop_schema_version_positive
        CHECK (version > 0)
);

CREATE TABLE hop_users (
    username      VARCHAR(255) PRIMARY KEY,
    password_hash VARCHAR(255) NOT NULL,
    roles         TEXT NOT NULL,
    enabled       BOOLEAN NOT NULL DEFAULT TRUE,
    CONSTRAINT chk_hop_users_username_trimmed_nonblank
        CHECK (username = BTRIM(username) AND CHAR_LENGTH(username) > 0),
    CONSTRAINT chk_hop_users_password_hash_nonblank
        CHECK (CHAR_LENGTH(BTRIM(password_hash)) > 0),
    CONSTRAINT chk_hop_users_roles_nonblank
        CHECK (CHAR_LENGTH(BTRIM(roles)) > 0)
);

CREATE UNIQUE INDEX idx_hop_users_username_lower
    ON hop_users (LOWER(username));
