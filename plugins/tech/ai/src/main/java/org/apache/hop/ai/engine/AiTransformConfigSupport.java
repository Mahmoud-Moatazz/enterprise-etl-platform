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

package org.apache.hop.ai.engine;

import com.fasterxml.jackson.databind.JsonNode;
import java.lang.reflect.Field;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.apache.commons.lang3.StringUtils;
import org.apache.hop.ai.advisor.AiProposal;
import org.apache.hop.core.Const;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.json.HopJson;
import org.apache.hop.core.util.Utils;
import org.apache.hop.metadata.api.HopMetadataProperty;
import org.apache.hop.metadata.api.IEnumHasCode;
import org.apache.hop.metadata.api.IEnumHasCodeAndDescription;
import org.apache.hop.metadata.util.ReflectionUtil;

/**
 * Copies extra hop_proposals parameters onto transform/action metadata via {@link
 * HopMetadataProperty} keys (including dotted nested paths such as {@code file.name} and nested
 * {@code List<T>} collections).
 */
public final class AiTransformConfigSupport {

  static final Set<String> TOPOLOGY_KEYS =
      Set.of(
          "transformpluginid",
          "actionpluginid",
          "name",
          "locationx",
          "locationy",
          "xml",
          "transformname",
          "actionname",
          "newname",
          "fromtransform",
          "totransform",
          "fromaction",
          "toaction",
          "enabled",
          "unconditional",
          "evaluation",
          "text",
          "width",
          "height",
          "typekey",
          "json",
          "id",
          "config");

  private AiTransformConfigSupport() {}

  public static boolean hasConfig(AiProposal proposal) {
    if (proposal == null || proposal.getParameters() == null) {
      return false;
    }
    String rawConfig = proposal.parameter("config");
    if (!Utils.isEmpty(rawConfig) && !rawConfig.trim().isEmpty()) {
      try {
        return !parseConfigParameters(proposal, true).isEmpty();
      } catch (HopException invalidConfig) {
        // Let validate() / apply() surface malformed JSON or non-object config errors.
        return true;
      }
    }
    return !configParameters(proposal).isEmpty();
  }

  /**
   * Validates {@code proposal} configuration against {@code target} without mutating {@code
   * target}. Returns {@code null} when valid, or an error message on failure.
   */
  public static String validate(Object target, AiProposal proposal) {
    if (proposal == null) {
      return null;
    }
    try {
      Map<String, String> parameters = parseConfigParameters(proposal, true);
      if (target != null) {
        applyInternal(target, parameters, false);
      }
      return null;
    } catch (HopException e) {
      return e.getMessage();
    }
  }

  public static void apply(Object target, AiProposal proposal) throws HopException {
    if (target == null || proposal == null) {
      return;
    }
    Map<String, String> parameters = parseConfigParameters(proposal, true);
    applyInternal(target, parameters, false);
    applyInternal(target, parameters, true);
  }

  public static void apply(Object target, Map<String, String> parameters) throws HopException {
    if (target == null || parameters == null || parameters.isEmpty()) {
      return;
    }
    applyInternal(target, parameters, false);
    applyInternal(target, parameters, true);
  }

  private static void applyInternal(
      Object target, Map<String, String> parameters, boolean writeValues) throws HopException {
    if (target == null || parameters == null || parameters.isEmpty()) {
      return;
    }
    for (Map.Entry<String, String> entry : parameters.entrySet()) {
      if (Utils.isEmpty(entry.getKey()) || entry.getValue() == null) {
        continue;
      }
      String path = canonicalPath(entry.getKey());
      if (Utils.isEmpty(entry.getValue())) {
        continue;
      }
      applyPath(target, path, entry.getValue(), writeValues);
    }
  }

  static Map<String, String> configParameters(AiProposal proposal) {
    try {
      return parseConfigParameters(proposal, false);
    } catch (HopException ignored) {
      return Map.of();
    }
  }

  private static Map<String, String> parseConfigParameters(
      AiProposal proposal, boolean strictConfig) throws HopException {
    Map<String, String> config = new LinkedHashMap<>();
    if (proposal == null || proposal.getParameters() == null) {
      return config;
    }
    String nested = proposal.parameter("config");
    if (!Utils.isEmpty(nested)) {
      String trimmed = nested.trim();
      if (strictConfig && !trimmed.startsWith("{")) {
        throw new HopException("Invalid config parameter: expected JSON object");
      }
      if (trimmed.startsWith("{")) {
        flattenJsonObject(nested, "", config, strictConfig);
      }
    }
    for (Map.Entry<String, String> entry : proposal.getParameters().entrySet()) {
      if (isTopologyKey(entry.getKey()) || Utils.isEmpty(entry.getValue())) {
        continue;
      }
      config.put(entry.getKey(), entry.getValue());
    }
    return config;
  }

  static boolean isTopologyKey(String key) {
    return !Utils.isEmpty(key) && TOPOLOGY_KEYS.contains(key.trim().toLowerCase(Locale.ROOT));
  }

  static String canonicalPath(String key) {
    if (Utils.isEmpty(key)) {
      return "";
    }
    String trimmed = key.trim();
    return switch (trimmed.toLowerCase(Locale.ROOT)) {
      case "connectionname", "database" -> "connection";
      case "filename", "file" -> "file.name";
      case "sheet", "sheetname", "sheet_name" -> "file.sheetname";
      case "extension" -> "file.extension";
      case "headerenabled" -> "header";
      case "sqlfromfile" -> "sql_from_file";
      default -> trimmed;
    };
  }

  static void applyPath(Object target, String path, String value) throws HopException {
    applyPath(target, path, value, true);
  }

  private static void applyPath(Object target, String path, String value, boolean writeValues)
      throws HopException {
    if (target == null || Utils.isEmpty(path) || value == null) {
      return;
    }
    String[] parts = path.split("\\.");
    Object current = target;
    Class<?> currentClass = target.getClass();
    for (int i = 0; i < parts.length - 1; i++) {
      Field field = findPropertyField(currentClass, parts[i]);
      if (field == null) {
        return;
      }
      if (List.class.isAssignableFrom(field.getType())) {
        throw new HopException(
            "Invalid dotted path '"
                + path
                + "': '"
                + parts[i]
                + "' is a List; provide a JSON array for '"
                + parts[i]
                + "'");
      }
      Object nested = null;
      if (current != null) {
        nested =
            ReflectionUtil.getFieldValue(current, field.getName(), isBooleanType(field.getType()));
      }
      if (nested == null) {
        nested = instantiateNestedObject(field.getType(), parts[i]);
        if (writeValues && current != null) {
          ReflectionUtil.setFieldValue(current, field.getName(), field.getType(), nested);
        }
      }
      current = writeValues ? nested : null;
      currentClass = field.getType();
    }

    Field leaf = findPropertyField(currentClass, parts[parts.length - 1]);
    if (leaf == null) {
      return;
    }
    if (List.class.isAssignableFrom(leaf.getType())) {
      List<Object> convertedList = convertListValue(leaf, value, path, writeValues);
      if (writeValues && current != null) {
        ReflectionUtil.setFieldValue(current, leaf.getName(), leaf.getType(), convertedList);
      }
      return;
    }
    Object converted = convertValue(leaf.getType(), value, path);
    if (writeValues && current != null) {
      ReflectionUtil.setFieldValue(current, leaf.getName(), leaf.getType(), converted);
    }
  }

  private static Object instantiateNestedObject(Class<?> type, String path) throws HopException {
    try {
      return type.getDeclaredConstructor().newInstance();
    } catch (Exception e) {
      throw new HopException(
          "Cannot instantiate nested metadata type "
              + type.getSimpleName()
              + " for property '"
              + path
              + "'",
          e);
    }
  }

  private static List<Object> convertListValue(
      Field listField, String rawJson, String path, boolean writeValues) throws HopException {
    JsonNode arrayNode;
    try {
      arrayNode = HopJson.newMapper().readTree(rawJson);
    } catch (Exception e) {
      throw new HopException(
          "Invalid JSON array for property '" + path + "' (expected List): " + safeMessage(e), e);
    }
    if (arrayNode == null || !arrayNode.isArray()) {
      throw new HopException(
          "Invalid value for property '" + path + "': expected JSON array for List");
    }

    Class<?> elementType = resolveListElementType(listField, path);
    List<Object> items = new ArrayList<>(arrayNode.size());
    for (int i = 0; i < arrayNode.size(); i++) {
      String itemPath = path + "[" + i + "]";
      JsonNode elementNode = arrayNode.get(i);
      if (elementNode == null || elementNode.isNull()) {
        if (elementType.isPrimitive()) {
          throw new HopException(
              "Invalid null element at '"
                  + itemPath
                  + "': expected "
                  + elementType.getSimpleName());
        }
        items.add(null);
        continue;
      }
      if (isScalarOrEnum(elementType)) {
        if (elementNode.isObject() || elementNode.isArray()) {
          throw new HopException(
              "Invalid value for property '"
                  + itemPath
                  + "': expected "
                  + elementType.getSimpleName()
                  + ", got JSON "
                  + (elementNode.isArray() ? "array" : "object"));
        }
        items.add(convertValue(elementType, elementNode.asText(""), itemPath));
      } else {
        if (!elementNode.isObject()) {
          throw new HopException(
              "Invalid value for property '"
                  + itemPath
                  + "': expected JSON object for "
                  + elementType.getSimpleName());
        }
        Object element = instantiateNestedObject(elementType, itemPath);
        applyJsonObject(element, elementType, elementNode, itemPath, writeValues);
        items.add(element);
      }
    }
    return items;
  }

  private static void applyJsonObject(
      Object target,
      Class<?> targetClass,
      JsonNode objectNode,
      String basePath,
      boolean writeValues)
      throws HopException {
    var fields = objectNode.fields();
    while (fields.hasNext()) {
      Map.Entry<String, JsonNode> entry = fields.next();
      String key = entry.getKey();
      String childPath = basePath + "." + key;
      JsonNode valueNode = entry.getValue();
      if (valueNode == null || valueNode.isNull()) {
        continue;
      }
      Field field = findPropertyField(targetClass, key);
      if (field == null) {
        throw new HopException(
            "Unknown property '" + childPath + "' on metadata type " + targetClass.getSimpleName());
      }
      if (List.class.isAssignableFrom(field.getType())) {
        if (!valueNode.isArray()) {
          throw new HopException(
              "Invalid value for property '" + childPath + "': expected JSON array for List");
        }
        List<Object> nestedList =
            convertListValue(field, valueNode.toString(), childPath, writeValues);
        if (writeValues && target != null) {
          ReflectionUtil.setFieldValue(target, field.getName(), field.getType(), nestedList);
        }
      } else if (valueNode.isObject()) {
        if (isScalarOrEnum(field.getType())) {
          throw new HopException(
              "Invalid value for property '"
                  + childPath
                  + "': expected "
                  + field.getType().getSimpleName()
                  + ", got JSON object");
        }
        Object nestedObj = instantiateNestedObject(field.getType(), childPath);
        applyJsonObject(nestedObj, field.getType(), valueNode, childPath, writeValues);
        if (writeValues && target != null) {
          ReflectionUtil.setFieldValue(target, field.getName(), field.getType(), nestedObj);
        }
      } else if (valueNode.isArray()) {
        throw new HopException(
            "Invalid value for property '"
                + childPath
                + "': expected "
                + field.getType().getSimpleName()
                + ", got JSON array");
      } else {
        String scalarText =
            valueNode.isTextual() || valueNode.isNumber() || valueNode.isBoolean()
                ? valueNode.asText("")
                : valueNode.toString();
        if (scalarText.isEmpty() && !String.class.equals(field.getType())) {
          throw new HopException(
              "Invalid empty value for property '"
                  + childPath
                  + "': expected "
                  + field.getType().getSimpleName());
        }
        Object converted = convertValue(field.getType(), scalarText, childPath);
        if (writeValues && target != null) {
          ReflectionUtil.setFieldValue(target, field.getName(), field.getType(), converted);
        }
      }
    }
  }

  private static Class<?> resolveListElementType(Field listField, String path) throws HopException {
    Type generic = listField.getGenericType();
    if (generic instanceof ParameterizedType pt && pt.getActualTypeArguments().length == 1) {
      Type arg = pt.getActualTypeArguments()[0];
      if (arg instanceof Class<?> elementClass) {
        return elementClass;
      }
    }
    throw new HopException(
        "Cannot determine element type for List property '"
            + path
            + "' ("
            + listField.getGenericType().getTypeName()
            + ")");
  }

  static Field findPropertyField(Class<?> clazz, String key) throws HopException {
    if (clazz == null || Utils.isEmpty(key)) {
      return null;
    }
    String targetKey = key.trim();
    int bestTier = Integer.MAX_VALUE;
    List<Field> bestMatches = new ArrayList<>();

    for (Field field : ReflectionUtil.findAllFields(clazz)) {
      HopMetadataProperty property = field.getAnnotation(HopMetadataProperty.class);
      if (property == null) {
        continue;
      }
      int tier = matchTier(field, property, targetKey);
      if (tier < 0) {
        continue;
      }
      if (tier < bestTier) {
        bestTier = tier;
        bestMatches.clear();
        bestMatches.add(field);
      } else if (tier == bestTier) {
        bestMatches.add(field);
      }
    }
    if (bestMatches.size() > 1) {
      throw new HopException(
          "Ambiguous property '"
              + targetKey
              + "' on "
              + clazz.getSimpleName()
              + ": matched multiple metadata fields");
    }
    return bestMatches.isEmpty() ? null : bestMatches.get(0);
  }

  private static int matchTier(Field field, HopMetadataProperty property, String key) {
    if (StringUtils.isNotEmpty(property.key())) {
      if (key.equals(property.key())) {
        return 1;
      }
      if (key.equalsIgnoreCase(property.key())) {
        return 2;
      }
    }
    if (StringUtils.isNotEmpty(property.groupKey())) {
      if (key.equals(property.groupKey())) {
        return 3;
      }
      if (key.equalsIgnoreCase(property.groupKey())) {
        return 4;
      }
    }
    if (StringUtils.isNotEmpty(property.injectionKey())) {
      if (key.equals(property.injectionKey())) {
        return 5;
      }
      if (key.equalsIgnoreCase(property.injectionKey())) {
        return 6;
      }
    }
    if (key.equals(field.getName())) {
      return 7;
    }
    if (key.equalsIgnoreCase(field.getName())) {
      return 8;
    }
    return -1;
  }

  static Object convertValue(Class<?> type, String value) throws HopException {
    return convertValue(type, value, "<value>");
  }

  static Object convertValue(Class<?> type, String value, String path) throws HopException {
    if (type == null || value == null) {
      throw new HopException("Missing type or value for property '" + path + "'");
    }
    if (String.class.equals(type)) {
      return value;
    }
    if (boolean.class.equals(type) || Boolean.class.equals(type)) {
      return parseBooleanStrict(value, path);
    }
    if (int.class.equals(type) || Integer.class.equals(type)) {
      try {
        return Integer.parseInt(value.trim());
      } catch (NumberFormatException e) {
        throw new HopException(
            "Invalid value '" + value + "' for property '" + path + "': expected int", e);
      }
    }
    if (long.class.equals(type) || Long.class.equals(type)) {
      try {
        return Long.parseLong(value.trim());
      } catch (NumberFormatException e) {
        throw new HopException(
            "Invalid value '" + value + "' for property '" + path + "': expected long", e);
      }
    }
    if (double.class.equals(type) || Double.class.equals(type)) {
      try {
        return Double.parseDouble(value.trim());
      } catch (NumberFormatException e) {
        throw new HopException(
            "Invalid value '" + value + "' for property '" + path + "': expected double", e);
      }
    }
    if (float.class.equals(type) || Float.class.equals(type)) {
      try {
        return Float.parseFloat(value.trim());
      } catch (NumberFormatException e) {
        throw new HopException(
            "Invalid value '" + value + "' for property '" + path + "': expected float", e);
      }
    }
    if (type.isEnum()) {
      return convertEnumValue(type, value, path);
    }
    throw new HopException(
        "Unsupported value type for property '" + path + "': expected " + type.getSimpleName());
  }

  private static Object convertEnumValue(Class<?> enumType, String rawValue, String path)
      throws HopException {
    Object[] constants = enumType.getEnumConstants();
    if (constants == null || constants.length == 0) {
      throw new HopException(
          "Invalid enum value '" + rawValue + "' for property '" + path + "': empty enum");
    }
    String candidate = rawValue.trim();
    int paren = candidate.indexOf(" (");
    String stripped =
        paren > 0 && candidate.endsWith(")") ? candidate.substring(0, paren).trim() : candidate;

    for (Object constant : constants) {
      Enum<?> e = (Enum<?>) constant;
      if (e.name().equalsIgnoreCase(candidate) || e.name().equalsIgnoreCase(stripped)) {
        return constant;
      }
    }
    for (Object constant : constants) {
      if (constant instanceof IEnumHasCode hasCode && !Utils.isEmpty(hasCode.getCode())) {
        if (hasCode.getCode().equalsIgnoreCase(candidate)
            || hasCode.getCode().equalsIgnoreCase(stripped)) {
          return constant;
        }
      }
    }
    for (Object constant : constants) {
      if (constant instanceof IEnumHasCodeAndDescription hasDesc
          && !Utils.isEmpty(hasDesc.getDescription())) {
        if (hasDesc.getDescription().equalsIgnoreCase(candidate)) {
          return constant;
        }
      }
    }

    List<String> allowed = new ArrayList<>(constants.length);
    for (Object constant : constants) {
      if (constant instanceof IEnumHasCode hasCode && !Utils.isEmpty(hasCode.getCode())) {
        allowed.add(hasCode.getCode());
      } else {
        allowed.add(((Enum<?>) constant).name());
      }
    }
    throw new HopException(
        "Invalid enum value '"
            + rawValue
            + "' for property '"
            + path
            + "': expected "
            + enumType.getSimpleName()
            + " "
            + allowed);
  }

  private static boolean parseBooleanStrict(String value, String path) throws HopException {
    String normalized = Const.NVL(value, "").trim().toUpperCase(Locale.ROOT);
    if ("Y".equals(normalized)
        || "YES".equals(normalized)
        || "TRUE".equals(normalized)
        || "1".equals(normalized)) {
      return true;
    }
    if ("N".equals(normalized)
        || "NO".equals(normalized)
        || "FALSE".equals(normalized)
        || "0".equals(normalized)) {
      return false;
    }
    throw new HopException(
        "Invalid boolean value '"
            + value
            + "' for property '"
            + path
            + "': expected boolean (true/false/Y/N)");
  }

  static boolean parseBoolean(String value) {
    String normalized = Const.NVL(value, "").trim().toUpperCase(Locale.ROOT);
    return "Y".equals(normalized)
        || "YES".equals(normalized)
        || "TRUE".equals(normalized)
        || "1".equals(normalized);
  }

  static boolean isBooleanType(Class<?> type) {
    return boolean.class.equals(type) || Boolean.class.equals(type);
  }

  private static boolean isScalarOrEnum(Class<?> type) {
    return type.isPrimitive()
        || type.isEnum()
        || String.class.equals(type)
        || Boolean.class.equals(type)
        || Integer.class.equals(type)
        || Long.class.equals(type)
        || Double.class.equals(type)
        || Float.class.equals(type);
  }

  static void flattenJsonObject(String json, String prefix, Map<String, String> target) {
    try {
      flattenJsonObject(json, prefix, target, false);
    } catch (HopException ignored) {
      // Preserved for non-strict inspection.
    }
  }

  static void flattenJsonObject(
      String json, String prefix, Map<String, String> target, boolean strict) throws HopException {
    try {
      JsonNode root = HopJson.newMapper().readTree(json);
      if (strict && (root == null || !root.isObject())) {
        throw new HopException("Invalid config parameter: expected JSON object");
      }
      flattenJsonNode(root, prefix, target);
    } catch (HopException e) {
      throw e;
    } catch (Exception e) {
      if (strict) {
        throw new HopException("Invalid config JSON: " + safeMessage(e), e);
      }
    }
  }

  static void flattenJsonNode(JsonNode node, String prefix, Map<String, String> target) {
    if (node == null || !node.isObject()) {
      return;
    }
    node.fields()
        .forEachRemaining(
            entry -> {
              String key = Utils.isEmpty(prefix) ? entry.getKey() : prefix + "." + entry.getKey();
              JsonNode value = entry.getValue();
              if (value == null || value.isNull()) {
                return;
              }
              if (value.isObject()) {
                flattenJsonNode(value, key, target);
              } else if (value.isArray()) {
                target.put(key, value.toString());
              } else {
                String text =
                    value.isTextual() || value.isNumber() || value.isBoolean()
                        ? value.asText("")
                        : value.toString();
                if (!Utils.isEmpty(text)) {
                  target.put(key, text);
                }
              }
            });
  }

  private static String safeMessage(Throwable t) {
    return t == null || Utils.isEmpty(t.getMessage())
        ? (t == null ? "Unknown error" : t.getClass().getSimpleName())
        : t.getMessage();
  }
}
