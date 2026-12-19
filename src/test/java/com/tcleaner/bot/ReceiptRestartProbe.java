package com.tcleaner.bot;

import com.tcleaner.ai.AiVault;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Runs in a separate JVM to ensure a receipt is not merely held in memory. */
public class ReceiptRestartProbe {
    public static void main(String[] args) {
        var db = new JdbcTemplate(new DriverManagerDataSource("jdbc:sqlite:" + args[0]));
        var vault = new AiVault(db, args[1], "");
        if (!vault.hasReceipt(42, args[2]) || vault.unsentAnswer(42, args[2]).isPresent()) {
            throw new AssertionError("Confirmed fragment was not protected after process restart");
        }
    }
}
