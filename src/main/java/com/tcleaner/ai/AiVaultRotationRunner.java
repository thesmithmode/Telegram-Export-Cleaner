package com.tcleaner.ai;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.SmartInitializingSingleton;

/** Runs the recoverable vault rewrap before the web server starts accepting requests. */
@Component
public class AiVaultRotationRunner implements SmartInitializingSingleton {
    private static final Logger log = LoggerFactory.getLogger(AiVaultRotationRunner.class);

    private final AiVault vault;

    public AiVaultRotationRunner(AiVault vault) {
        this.vault = vault;
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (!vault.previousKeyConfigured()) {
            return;
        }
        if (!vault.rotationConfigured()) {
            throw new IllegalStateException("AI vault rotation needs distinct valid current and previous keys with AI analysis enabled");
        }
        AiVault.RotationResult result = vault.rewrapStoredData();
        log.info("AI vault key rotation complete: {} credentials and {} snapshots rewrapped",
                result.credentialsRewrapped(), result.snapshotsRewrapped());
    }
}
