package dev.optimistic.chatattestation.crypto;

import com.google.gson.reflect.TypeToken;
import dev.optimistic.chatattestation.KeyManifest;
import dev.optimistic.chatattestation.KeyManifestDisk;
import dev.optimistic.chatattestation.config.ConfigurationManager;
import net.jodah.expiringmap.ExpirationPolicy;
import net.jodah.expiringmap.ExpiringMap;
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters;
import org.bouncycastle.crypto.util.PrivateKeyFactory;
import org.bouncycastle.crypto.util.PrivateKeyInfoFactory;
import org.bouncycastle.math.ec.rfc8032.Ed25519;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.StampedLock;
import java.util.function.Function;
import java.util.stream.Collectors;

import static dev.optimistic.chatattestation.util.Constants.*;

public final class SigningManager implements SigningManagerAPI {
  public static final SigningManager INSTANCE = new SigningManager();
  public static final long PERIOD = 10_000L;
  public final byte[] selfHash;
  private final ExecutorService requestExecutor = Executors.newCachedThreadPool(DAEMON_THREAD_FACTORY);
  private final StampedLock lock = new StampedLock();
  private final Map<String, KeyManifestDisk> manifests;
  private final Set<String> nicks = new HashSet<>();
  private final Map<WrappedByteArray, LoadedKey> hashToKey = new HashMap<>();
  private final Map<String, Set<Ed25519PublicKeyParameters>> nickToAllowedKeys = new HashMap<>();
  private final Set<WrappedByteArray> usedSignatures = Collections.newSetFromMap(
    ExpiringMap.builder()
      .expirationPolicy(ExpirationPolicy.CREATED)
      .expiration(PERIOD, TimeUnit.MILLISECONDS)
      .maxSize(16384)
      .build()
  );
  private final Path cachePath;
  private final Ed25519PrivateKeyParameters selfKey;

  private SigningManager() {
    final var gameDir = LOADER.getGameDir();
    this.cachePath = gameDir.resolve("data").resolve(MOD_ID + "-cache.json");

    final var cacheParent = this.cachePath.getParent();
    final boolean orphan = Files.notExists(cacheParent);

    try {
      if (orphan) Files.createDirectories(cacheParent);

      if (orphan || Files.notExists(this.cachePath)) {
        this.manifests = new HashMap<>();
      } else {
        this.manifests = GSON.fromJson(
          Files.newBufferedReader(this.cachePath),
          new TypeToken<>() {

          }
        );
      }
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to initialize cache", e);
    }

    final var legacyKeyPath = gameDir.resolve(MOD_ID + ".key");
    final var keyPath = gameDir.resolve(MOD_ID + ".priv.key");

    if (Files.exists(legacyKeyPath)) {
      try {
        Files.move(legacyKeyPath, keyPath);
      } catch (IOException e) {
        throw new IllegalStateException("Failed to rename legacy key path");
      }
    }

    if (Files.notExists(keyPath)) {
      try {
        this.selfKey = new Ed25519PrivateKeyParameters(SecureRandom.getInstanceStrong());
      } catch (NoSuchAlgorithmException e) {
        throw new IllegalArgumentException("JVM does not provide strong secure random impl", e);
      }

      this.savePrivateKey(keyPath);
    } else {
      final byte[] keyData;

      try {
        keyData = Files.readAllBytes(keyPath);
      } catch (IOException e) {
        throw new UncheckedIOException("Failed to load stored private key", e);
      }

      if (keyData.length == 32) {
        this.selfKey = new Ed25519PrivateKeyParameters(keyData);
        this.savePrivateKey(keyPath);
      } else {
        final var extractedData = Base64.getDecoder().decode(
          new String(keyData, StandardCharsets.UTF_8)
            .lines()
            .filter(l -> !l.startsWith("-"))
            .map(String::trim)
            .collect(Collectors.joining())
        );

        try {
          this.selfKey = (Ed25519PrivateKeyParameters) PrivateKeyFactory.createKey(extractedData);
        } catch (IOException e) {
          throw new IllegalArgumentException("Invalid private key", e);
        }
      }
    }

    final var encodedPublicKey = this.selfKey.generatePublicKey().getEncoded();
    this.selfHash = createHash(encodedPublicKey);
    LOGGER.info(
      "Encoded public key: {}",
      Base64.getEncoder().encodeToString(encodedPublicKey)
    );

    @SuppressWarnings("resource") final var scheduler = Executors
      .newSingleThreadScheduledExecutor(DAEMON_THREAD_FACTORY);
    scheduler.scheduleAtFixedRate(
      this::refetchKeys,
      0,
      1,
      TimeUnit.MINUTES
    );
  }

  public static void init() {
    LOADER.getEntrypoints("opt:chat-attestation/api-entrypoint-v0", Entrypointv0.class)
      .forEach(entrypoint -> entrypoint.accept(INSTANCE));
  }

  public static byte[] createHash(byte[] input) {
    final MessageDigest messageDigest;
    try {
      messageDigest = MessageDigest.getInstance("SHA3-224");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("JVM does not have SHA3-224 support", e);
    }

    return Arrays.copyOfRange(messageDigest.digest(input), 0, 16);
  }

  private void savePrivateKey(Path keyPath) {
    try (final var out = Files.newBufferedWriter(keyPath)) {
      out.write("-----BEGIN PRIVATE KEY-----\n");

      final var encoded = Base64.getEncoder().encodeToString(
        PrivateKeyInfoFactory.createPrivateKeyInfo(
          this.selfKey
        ).getEncoded()
      );
      out.write(encoded);
      out.write("\n-----END PRIVATE KEY-----");
      out.flush();
    } catch (IOException e) {
      throw new IllegalStateException("Failed to save private key", e);
    }
  }

  private CompletableFuture<Optional<KeyManifestDisk>> refetchManifest(String url, KeyManifestDisk.Cache cache) {
    return CompletableFuture.supplyAsync(() -> {
      try (final var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build()) {
        var builder = HttpRequest.newBuilder(URI.create(url)).GET();

        if (cache.etag() != null) builder = builder.header("If-None-Match", cache.etag());
        if (cache.lastModified() != null) builder = builder.header("If-Modified-Since", cache.lastModified());

        final var response = client.send(
          builder.build(),
          HttpResponse.BodyHandlers.ofString()
        );

        if (response.statusCode() == 304) return Optional.empty();

        return Optional.of(new KeyManifestDisk(
          KeyManifestDisk.Cache.from(response),
          GSON.fromJson(response.body(), KeyManifest.class)
        ));
      } catch (Exception e) {
        throw new CompletionException("Failed to fetch manifest", e);
      }
    }, this.requestExecutor);
  }

  public void refetchKeys() {
    final var futures = ConfigurationManager.INSTANCE.config.keyManifestUrls.stream()
      .collect(
        Collectors.toMap(
          Function.identity(),
          url -> {
            final var existingManifest = manifests.get(url);
            final var cache = existingManifest == null
              ? KeyManifestDisk.Cache.EMPTY
              : Objects.requireNonNullElse(existingManifest.cache(), KeyManifestDisk.Cache.EMPTY);

            return this.refetchManifest(url, cache);
          })
      );

    for (final var futureEntry : futures.entrySet()) {
      final String manifest = futureEntry.getKey();

      try {
        final var newManifest = futureEntry.getValue().join();
        if (newManifest.isEmpty()) continue;

        this.manifests.put(manifest, newManifest.get());
      } catch (Exception e) {
        LOGGER.warn("Fetching {} failed, cache will be used if present", manifest, e);
      }
    }

    try (final var writer = Files.newBufferedWriter(this.cachePath)) {
      GSON.toJson(this.manifests, writer);
      writer.flush();
    } catch (IOException e) {
      LOGGER.warn("Failed to save manifest cache", e);
    }

    this.reloadKeys();
  }

  private void reloadKeys() {
    final long writeLock = this.lock.writeLock();

    try {
      this.hashToKey.clear();
      this.nicks.clear();
      this.nickToAllowedKeys.clear();

      for (final var entry : this.manifests.entrySet()) {
        final var manifestUrl = entry.getKey();

        for (final var keyToClaim : entry.getValue().manifest().keyToClaims().entrySet()) {
          final var rawKey = Base64.getDecoder()
            .decode(keyToClaim.getKey());
          final var loadedKey = this.hashToKey.computeIfAbsent(
            new WrappedByteArray(
              createHash(rawKey)
            ),
            _ -> new LoadedKey(
              new Ed25519PublicKeyParameters(rawKey),
              new HashMap<>()
            )
          );

          final var keyClaims = keyToClaim.getValue();
          final var claims = loadedKey.manifestUrlToClaims.computeIfAbsent(manifestUrl, _ -> new HashSet<>());
          claims.addAll(keyClaims);

          for (final var claim : keyClaims) {
            this.nicks.add(claim.toLowerCase());
            this.nickToAllowedKeys.computeIfAbsent(claim, _ -> new HashSet<>()).add(loadedKey.bc);
          }
        }
      }
    } finally {
      this.lock.unlockWrite(writeLock);
    }
  }

  public Response verifyClaim(byte[] msg, byte[] sig, byte[] key, long exp) {
    if (System.currentTimeMillis() > exp) return Response.ReusedSignature.INSTANCE;

    final long readLock = this.lock.readLock();

    try {
      final var wrappedSig = new WrappedByteArray(sig);
      if (!this.usedSignatures.add(wrappedSig)) return Response.ReusedSignature.INSTANCE;
      final var wrappedKey = new WrappedByteArray(key);
      final var loadedKey = this.hashToKey.get(wrappedKey);
      if (loadedKey == null) return Response.NoSuchKey.INSTANCE;

      if (!loadedKey.bc.verify(Ed25519.Algorithm.Ed25519, null, msg, 0, msg.length, sig, 0))
        return Response.InvalidSignature.INSTANCE;

      return new Response.SignatureValid(loadedKey);
    } finally {
      this.lock.unlockRead(readLock);
    }
  }

  public boolean doesNickRequireSignature(String nick) {
    return this.nicks.contains(nick.toLowerCase());
  }

  public byte[] createSignature(byte[] msg) {
    final byte[] signature = new byte[64];
    this.selfKey.sign(Ed25519.Algorithm.Ed25519, null, msg, 0, msg.length, signature, 0);
    return signature;
  }

  @Override
  public Set<String> getKeyManifestURLs() {
    final long readLock = this.lock.readLock();

    try {
      return Set.copyOf(this.manifests.keySet());
    } finally {
      this.lock.unlockRead(readLock);
    }
  }

  @Override
  public Set<String> getClaimedNicks() {
    final long readLock = this.lock.readLock();

    try {
      return Set.copyOf(this.nicks);
    } finally {
      this.lock.unlockRead(readLock);
    }
  }

  @Override
  public boolean isClaimedNick(String nick) {
    final long readLock = this.lock.readLock();

    try {
      return this.nicks.contains(nick);
    } finally {
      this.lock.unlockRead(readLock);
    }
  }

  @Override
  public Set<Ed25519PublicKeyParameters> getAcceptedKeys(String nick) {
    final long readLock = this.lock.readLock();

    try {
      return this.hashToKey.values().stream().map(LoadedKey::bc).collect(Collectors.toUnmodifiableSet());
    } finally {
      this.lock.unlockRead(readLock);
    }
  }

  @Override
  public Map<String, Set<Ed25519PublicKeyParameters>> getPublicKeys() {
    final long readLock = this.lock.readLock();

    try {
      return new HashMap<>(this.nickToAllowedKeys);
    } finally {
      this.lock.unlockRead(readLock);
    }
  }

  public sealed interface Response {
    final class NoSuchKey implements Response {
      public static final NoSuchKey INSTANCE = new NoSuchKey();

      private NoSuchKey() {

      }
    }

    final class InvalidSignature implements Response {
      public static final InvalidSignature INSTANCE = new InvalidSignature();

      private InvalidSignature() {

      }
    }

    final class ReusedSignature implements Response {
      public static final ReusedSignature INSTANCE = new ReusedSignature();

      private ReusedSignature() {

      }
    }

    record SignatureValid(LoadedKey key) implements Response {

    }
  }

  public static final class WrappedByteArray {
    private final byte[] arr;

    public WrappedByteArray(byte @Unmodifiable [] arr) {
      this.arr = arr;
    }

    @Override
    public String toString() {
      return HexFormat.of().formatHex(this.arr);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(this.arr);
    }

    @Override
    public boolean equals(Object obj) {
      return obj instanceof final WrappedByteArray wrappedByteArray && Arrays.equals(wrappedByteArray.arr, this.arr);
    }
  }


  public record LoadedKey(Ed25519PublicKeyParameters bc, Map<String, Set<String>> manifestUrlToClaims) {

  }
}
