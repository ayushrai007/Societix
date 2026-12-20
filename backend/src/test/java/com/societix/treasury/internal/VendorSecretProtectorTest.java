package com.societix.treasury.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.societix.treasury.internal.VendorSecretProtector.Kind;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class VendorSecretProtectorTest {

    private static final String VENDOR_KEY = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=";
    private static final String PHONE_KEY = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";

    @Test
    void encryptsAndDecryptsWithoutStoringTheValueInClear() {
        VendorSecretProtector protector = new VendorSecretProtector(VENDOR_KEY, PHONE_KEY);

        byte[] encrypted = protector.encrypt(Kind.PAN, "ABCDE1234F");

        assertThat(new String(encrypted, StandardCharsets.ISO_8859_1)).doesNotContain("ABCDE1234F");
        assertThat(protector.decrypt(Kind.PAN, encrypted)).isEqualTo("ABCDE1234F");
    }

    @Test
    void aPanCiphertextCannotBeReadAsABankAccount() {
        VendorSecretProtector protector = new VendorSecretProtector(VENDOR_KEY, PHONE_KEY);

        byte[] encrypted = protector.encrypt(Kind.PAN, "ABCDE1234F");

        assertThatThrownBy(() -> protector.decrypt(Kind.BANK_ACCOUNT, encrypted))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void fallsBackToThePhoneKeyAndFailsClosedWithoutAnyKey() {
        VendorSecretProtector fallback = new VendorSecretProtector("", PHONE_KEY);
        VendorSecretProtector phoneOnly = new VendorSecretProtector(PHONE_KEY, "");
        assertThat(phoneOnly.decrypt(Kind.BANK_ACCOUNT, fallback.encrypt(Kind.BANK_ACCOUNT, "50100123456789")))
                .isEqualTo("50100123456789");

        VendorSecretProtector none = new VendorSecretProtector("", "");
        assertThat(none.isConfigured()).isFalse();
        assertThatThrownBy(() -> none.encrypt(Kind.PAN, "ABCDE1234F")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new VendorSecretProtector("c2hvcnQ=", PHONE_KEY))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
