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

package org.apache.hop.ui.hopgui.files;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.apache.hop.core.security.HopSecurityContext;

/**
 * Validates and persists user-uploaded ETL data files under a per-user subdirectory of the
 * configured upload root (default {@code /hop_files/{username}/{filename}}).
 */
public final class UserUploadedFileService {

  public static final String ENV_UPLOAD_DIR = "HOP_UPLOAD_DIR";
  public static final String ENV_UPLOAD_MAX_BYTES = "HOP_UPLOAD_MAX_BYTES";
  public static final String ENV_UPLOAD_ALLOWED_EXTENSIONS = "HOP_UPLOAD_ALLOWED_EXTENSIONS";

  public static final String DEFAULT_UPLOAD_DIR = "/hop_files";
  public static final long DEFAULT_MAX_UPLOAD_BYTES = 50L * 1024L * 1024L;
  public static final List<String> DEFAULT_ALLOWED_EXTENSIONS =
      List.of(".csv", ".txt", ".tsv", ".xlsx", ".xls", ".json", ".xml", ".dat");

  private static final Pattern EXTENSION_BODY_PATTERN = Pattern.compile("^[a-z0-9]{1,16}$");
  private static final Pattern SAFE_USER_CHARS = Pattern.compile("[^a-z0-9._-]");
  private static final Pattern HAS_ALPHANUMERIC = Pattern.compile("[a-z0-9]");
  private static final Pattern WINDOWS_RESERVED_NAME =
      Pattern.compile("^(?i)(?:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\\..*)?$");
  private static final int MAX_FILENAME_LENGTH = 255;
  private static final int COPY_BUFFER_SIZE = 8192;

  private final Path rootDirectory;
  private final long maxUploadBytes;
  private final Set<String> allowedExtensions;

  public UserUploadedFileService(
      Path rootDirectory, long maxUploadBytes, Set<String> allowedExtensions) {
    if (rootDirectory == null) {
      throw new IllegalArgumentException("Upload root directory must not be null.");
    }
    if (maxUploadBytes <= 0) {
      throw new IllegalArgumentException("Maximum upload size must be positive.");
    }
    this.rootDirectory = rootDirectory.toAbsolutePath().normalize();
    this.maxUploadBytes = maxUploadBytes;
    Set<String> normalized =
        (allowedExtensions == null || allowedExtensions.isEmpty())
            ? new LinkedHashSet<>(DEFAULT_ALLOWED_EXTENSIONS)
            : normalizeExtensions(allowedExtensions);
    if (normalized.isEmpty()) {
      normalized = new LinkedHashSet<>(DEFAULT_ALLOWED_EXTENSIONS);
    }
    this.allowedExtensions = Collections.unmodifiableSet(normalized);
  }

  public static UserUploadedFileService fromEnvironment() {
    String rawDir = System.getenv(ENV_UPLOAD_DIR);
    Path root =
        (rawDir == null || rawDir.isBlank()) ? Path.of(DEFAULT_UPLOAD_DIR) : Path.of(rawDir.trim());
    long maxBytes = parseMaxBytes(System.getenv(ENV_UPLOAD_MAX_BYTES));
    Set<String> extensions = parseAllowedExtensions(System.getenv(ENV_UPLOAD_ALLOWED_EXTENSIONS));
    return new UserUploadedFileService(root, maxBytes, extensions);
  }

  public static long parseMaxBytes(String raw) {
    if (raw == null || raw.isBlank()) {
      return DEFAULT_MAX_UPLOAD_BYTES;
    }
    try {
      long parsed = Long.parseLong(raw.trim());
      return parsed > 0 ? parsed : DEFAULT_MAX_UPLOAD_BYTES;
    } catch (NumberFormatException e) {
      return DEFAULT_MAX_UPLOAD_BYTES;
    }
  }

  public static Set<String> parseAllowedExtensions(String raw) {
    if (raw == null || raw.isBlank()) {
      return Collections.unmodifiableSet(new LinkedHashSet<>(DEFAULT_ALLOWED_EXTENSIONS));
    }
    Set<String> parsed = new LinkedHashSet<>();
    for (String token : raw.split(",")) {
      String ext = normalizeExtension(token);
      if (ext != null) {
        parsed.add(ext);
      }
    }
    if (parsed.isEmpty()) {
      return Collections.unmodifiableSet(new LinkedHashSet<>(DEFAULT_ALLOWED_EXTENSIONS));
    }
    return Collections.unmodifiableSet(parsed);
  }

  public Path getRootDirectory() {
    return rootDirectory;
  }

  public long getMaxUploadBytes() {
    return maxUploadBytes;
  }

  public Set<String> getAllowedExtensions() {
    return allowedExtensions;
  }

  public String getFileDialogFilterExtensions() {
    return String.join(",", allowedExtensions);
  }

  public UploadResult storeUploadedFile(
      String authenticatedUsername, String originalFilename, Path tempSource) throws IOException {
    String userDirName = sanitizeUserDirectory(authenticatedUsername);
    String safeFilename = validateFilename(originalFilename);

    if (tempSource == null || !Files.isRegularFile(tempSource, LinkOption.NOFOLLOW_LINKS)) {
      throw new IOException("Uploaded source file is missing or invalid.");
    }
    long sourceSize = Files.size(tempSource);
    if (sourceSize > maxUploadBytes) {
      throw new IOException(
          "Uploaded file exceeds the maximum allowed size of " + formatSize(maxUploadBytes) + ".");
    }

    Path canonicalRoot = ensureSafeDirectory(rootDirectory);
    Path userDir = canonicalRoot.resolve(userDirName).normalize();
    if (!userDir.startsWith(canonicalRoot) || !canonicalRoot.equals(userDir.getParent())) {
      throw new SecurityException("Resolved user directory escapes upload root.");
    }
    Path canonicalUserDir = ensureSafeDirectory(userDir);
    if (!canonicalUserDir.startsWith(canonicalRoot)
        || !canonicalRoot.equals(canonicalUserDir.getParent())) {
      throw new SecurityException("Canonical user directory escapes upload root.");
    }

    Path target = canonicalUserDir.resolve(safeFilename).normalize();
    if (!target.startsWith(canonicalUserDir) || !canonicalUserDir.equals(target.getParent())) {
      throw new SecurityException("Resolved target file escapes user upload directory.");
    }
    if (Files.isSymbolicLink(target)) {
      throw new IOException("Target path cannot be a symbolic link.");
    }
    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
      throw new FileAlreadyExistsException(
          safeFilename,
          null,
          "A file named '" + safeFilename + "' already exists in your upload folder.");
    }

    Path staged = canonicalUserDir.resolve(".upload-" + UUID.randomUUID() + ".tmp");
    long bytesWritten;
    try {
      bytesWritten = copyWithLimit(tempSource, staged, maxUploadBytes);
      moveWithoutOverwrite(staged, target, maxUploadBytes);
    } finally {
      try {
        Files.deleteIfExists(staged);
      } catch (IOException ignored) {
        // Best-effort cleanup of staged temp file.
      }
    }
    return new UploadResult(safeFilename, userDirName, target, bytesWritten);
  }

  public String validateFilename(String rawFilename) {
    if (rawFilename == null) {
      throw new IllegalArgumentException("Filename is required.");
    }
    if (rawFilename.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Filename contains invalid control characters.");
    }
    for (int i = 0; i < rawFilename.length(); i++) {
      char c = rawFilename.charAt(i);
      if (c < 0x20 || c == 0x7F) {
        throw new IllegalArgumentException("Filename contains invalid control characters.");
      }
    }
    if (rawFilename.contains("/") || rawFilename.contains("\\")) {
      throw new IllegalArgumentException("Filename must not contain path separators.");
    }
    String trimmed = rawFilename.trim();
    if (trimmed.isEmpty()) {
      throw new IllegalArgumentException("Filename is required.");
    }
    if (!trimmed.equals(rawFilename)) {
      throw new IllegalArgumentException("Filename must not start or end with whitespace.");
    }
    if (trimmed.equals(".") || trimmed.equals("..") || trimmed.contains("..")) {
      throw new IllegalArgumentException("Filename contains invalid path traversal sequence.");
    }
    if (trimmed.endsWith(".")) {
      throw new IllegalArgumentException("Filename must not end with a dot.");
    }
    if (trimmed.length() > MAX_FILENAME_LENGTH) {
      throw new IllegalArgumentException("Filename is too long.");
    }
    if (WINDOWS_RESERVED_NAME.matcher(trimmed).matches()) {
      throw new IllegalArgumentException("Filename uses a reserved system name.");
    }

    int lastDot = trimmed.lastIndexOf('.');
    if (lastDot <= 0 || lastDot == trimmed.length() - 1) {
      throw new IllegalArgumentException(
          "Filename must include an allowed extension: " + getFileDialogFilterExtensions());
    }
    String extension = trimmed.substring(lastDot).toLowerCase(Locale.ROOT);
    if (!allowedExtensions.contains(extension)) {
      throw new IllegalArgumentException(
          "File extension '"
              + extension
              + "' is not allowed. Allowed extensions: "
              + getFileDialogFilterExtensions());
    }
    return trimmed;
  }

  public static String sanitizeUserDirectory(String authenticatedUsername) {
    if (authenticatedUsername == null) {
      throw new SecurityException("An authenticated user is required to upload files.");
    }
    String trimmed = authenticatedUsername.trim();
    if (trimmed.isEmpty() || HopSecurityContext.ANONYMOUS_USERNAME.equalsIgnoreCase(trimmed)) {
      throw new SecurityException("An authenticated user is required to upload files.");
    }
    for (int i = 0; i < trimmed.length(); i++) {
      char c = trimmed.charAt(i);
      if (c < 0x20 || c == 0x7F) {
        throw new IllegalArgumentException("Authenticated username contains invalid characters.");
      }
    }
    if (trimmed.contains("/")
        || trimmed.contains("\\")
        || trimmed.equals(".")
        || trimmed.equals("..")) {
      throw new IllegalArgumentException("Authenticated username cannot contain path separators.");
    }
    String lower = trimmed.toLowerCase(Locale.ROOT);
    if (!HAS_ALPHANUMERIC.matcher(lower).find()) {
      throw new IllegalArgumentException(
          "Authenticated username must contain at least one letter or digit.");
    }
    boolean needsSanitization = SAFE_USER_CHARS.matcher(lower).find() || lower.contains("..");
    if (!needsSanitization) {
      return lower;
    }
    String normalized = SAFE_USER_CHARS.matcher(lower).replaceAll("_");
    while (normalized.contains("..")) {
      normalized = normalized.replace("..", "_");
    }
    if (normalized.isBlank() || !HAS_ALPHANUMERIC.matcher(normalized).find()) {
      throw new IllegalArgumentException("Authenticated username cannot be mapped to a directory.");
    }
    return normalized + "-" + shortHash(lower);
  }

  private static String shortHash(String value) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
      StringBuilder hex = new StringBuilder(8);
      for (int i = 0; i < 4; i++) {
        hex.append(String.format(Locale.ROOT, "%02x", hash[i]));
      }
      return hex.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 MessageDigest is unavailable.", e);
    }
  }

  public static String formatSize(long bytes) {
    if (bytes < 1024L) {
      return bytes + " B";
    }
    double kb = bytes / 1024.0;
    if (kb < 1024.0) {
      return String.format(Locale.ROOT, "%.1f KB", kb);
    }
    double mb = kb / 1024.0;
    return String.format(Locale.ROOT, "%.1f MB", mb);
  }

  private static Path ensureSafeDirectory(Path directory) throws IOException {
    if (Files.isSymbolicLink(directory)) {
      throw new IOException("Upload directory cannot be a symbolic link.");
    }
    if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
      Files.createDirectories(directory);
    }
    if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
      throw new IOException("Upload path is not a directory.");
    }
    return directory.toRealPath(LinkOption.NOFOLLOW_LINKS);
  }

  private static long copyWithLimit(Path source, Path destination, long maxBytes)
      throws IOException {
    long total = 0L;
    byte[] buffer = new byte[COPY_BUFFER_SIZE];
    try (InputStream in = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS);
        OutputStream out =
            Files.newOutputStream(
                destination, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
      int read;
      while ((read = in.read(buffer)) >= 0) {
        total += read;
        if (total > maxBytes) {
          throw new IOException(
              "Uploaded file exceeds the maximum allowed size of " + formatSize(maxBytes) + ".");
        }
        out.write(buffer, 0, read);
      }
    }
    return total;
  }

  private static void moveWithoutOverwrite(Path staged, Path target, long maxBytes)
      throws IOException {
    try {
      Files.createLink(target, staged);
      return;
    } catch (FileAlreadyExistsException e) {
      throw duplicateFileException(target, e);
    } catch (UnsupportedOperationException e) {
      // Hard links are not supported by this filesystem; fall back to CREATE_NEW copy below.
    }

    try {
      copyWithLimit(staged, target, maxBytes);
    } catch (FileAlreadyExistsException e) {
      throw duplicateFileException(target, e);
    } catch (IOException | RuntimeException e) {
      try {
        Files.deleteIfExists(target);
      } catch (IOException ignored) {
        // Best-effort cleanup of partial destination file created by this attempt.
      }
      throw e;
    }
  }

  private static FileAlreadyExistsException duplicateFileException(
      Path target, FileAlreadyExistsException cause) {
    String name = target.getFileName().toString();
    FileAlreadyExistsException ex =
        new FileAlreadyExistsException(
            name, null, "A file named '" + name + "' already exists in your upload folder.");
    ex.initCause(cause);
    return ex;
  }

  private static Set<String> normalizeExtensions(Set<String> rawExtensions) {
    Set<String> normalized = new LinkedHashSet<>();
    for (String entry : rawExtensions) {
      String ext = normalizeExtension(entry);
      if (ext != null) {
        normalized.add(ext);
      }
    }
    return normalized;
  }

  private static String normalizeExtension(String token) {
    if (token == null) {
      return null;
    }
    String trimmed = token.trim().toLowerCase(Locale.ROOT);
    if (trimmed.isEmpty()) {
      return null;
    }
    String body = trimmed.startsWith(".") ? trimmed.substring(1) : trimmed;
    if (!EXTENSION_BODY_PATTERN.matcher(body).matches()) {
      return null;
    }
    return "." + body;
  }

  public record UploadResult(
      String filename, String userDirectoryName, Path storedPath, long sizeBytes) {}
}
