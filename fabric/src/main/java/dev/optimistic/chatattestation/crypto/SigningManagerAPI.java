package dev.optimistic.chatattestation.crypto;

import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters;

import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Parts of the signing manager logic exposed without the risk of breaking changes
 */
public interface SigningManagerAPI {
  /**
   * @return a snapshot of currently used key manifest URLs
   */
  Set<String> getKeyManifestURLs();

  /**
   * isClaimedNick should be preferred in almost all cases, as it does not require cloning the set
   *
   * @return a clone of claimed nicks
   */
  Set<String> getClaimedNicks();

  /**
   * Checks if a nick is claimed by a key manifest
   *
   * @param nick the nick to check
   * @return true if the nick is claimed by a manifest
   */
  boolean isClaimedNick(String nick);

  /**
   * Gets the accepted public keys for a nick
   *
   * @param nick the nick to return public keys for
   * @return a set containing the accepted public keys for a nick
   */
  Set<Ed25519PublicKeyParameters> getAcceptedKeys(String nick);

  /**
   * @return a map of nicks to accepted public keys
   */
  Map<String, Set<Ed25519PublicKeyParameters>> getPublicKeys();

  interface Entrypointv0 extends Consumer<SigningManagerAPI> {

  }
}
