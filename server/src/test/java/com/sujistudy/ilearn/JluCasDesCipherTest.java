package com.sujistudy.ilearn;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class JluCasDesCipherTest {

    @Test
    void matchesReferenceVectorsForSingleShortExactMultiBlockAndUnicodeInputs() {
        assertThat(JluCasDesCipher.encrypt("", "1", "2", "3")).isEmpty();
        assertThat(JluCasDesCipher.encrypt(null, "1", "2", "3")).isEmpty();
        assertThat(JluCasDesCipher.encrypt("a", "1", "2", "3")).isEqualTo("A62B4F77D5F8C6C7");
        assertThat(JluCasDesCipher.encrypt("abcd", "1", "2", "3")).isEqualTo("A9CF2704230383D1");
        assertThat(JluCasDesCipher.encrypt("userpassLT-12345", "1", "2", "3"))
                .isEqualTo("EB6D16D13160C8DC0303D47B562E51A93F87C346C8672F7C50B87714D462E933");
        assertThat(JluCasDesCipher.encrypt("吉大@1!", "1", "2", "3"))
                .isEqualTo("448E42E8B92C64B3BD2D248631100F73");
    }

    @Test
    void outputLengthIs16UppercaseHexCharsPerFourUtf16CharBlock() {
        String cipher = JluCasDesCipher.encrypt("20210001#Pass!LT-99999-cas", "1", "2", "3");
        assertThat(cipher).hasSize(((26 + 3) / 4) * 16).matches("[0-9A-F]+");
    }

    @Test
    void singleBlockEncryptionIsInvertibleWithReversedRoundKeys() {
        String sample = "吉A#9";
        int[] plain = JluCasDesCipher.strToBt(sample);
        int[] key1 = JluCasDesCipher.strToBt("1");
        int[] key2 = JluCasDesCipher.strToBt("2");
        int[] key3 = JluCasDesCipher.strToBt("3");

        int[] encrypted = JluCasDesCipher.enc(
                JluCasDesCipher.enc(JluCasDesCipher.enc(plain, key1), key2), key3);
        int[] recovered = decryptBlock(decryptBlock(decryptBlock(encrypted, key3), key2), key1);

        assertThat(recovered).isEqualTo(plain);
    }

    private static int[] decryptBlock(int[] cipher64, int[] key64) {
        int[][] keys = JluCasDesCipher.generateKeys(key64);
        int[] ip = JluCasDesCipher.initPermute(cipher64);
        int[] ipLeft = new int[32];
        int[] ipRight = new int[32];
        System.arraycopy(ip, 0, ipLeft, 0, 32);
        System.arraycopy(ip, 32, ipRight, 0, 32);

        for (int round = 15; round >= 0; round--) {
            int[] prevLeft = ipLeft;
            int[] prevRight = ipRight;
            ipLeft = prevRight;
            int[] expanded = JluCasDesCipher.expandPermute(prevRight);
            int[] xored = JluCasDesCipher.xor(expanded, keys[round]);
            int[] sBox = JluCasDesCipher.sBoxPermute(xored);
            int[] p = JluCasDesCipher.pPermute(sBox);
            ipRight = JluCasDesCipher.xor(p, prevLeft);
        }

        int[] finalData = new int[64];
        System.arraycopy(ipRight, 0, finalData, 0, 32);
        System.arraycopy(ipLeft, 0, finalData, 32, 32);
        return JluCasDesCipher.finallyPermute(finalData);
    }
}
