package com.sujistudy.ilearn;

import java.util.ArrayList;
import java.util.List;

/**
 * 吉林大学统一身份认证（cas.jlu.edu.cn/tpass）自定义三轮 DES 加密实现。
 * 逐位复刻吉大 des.js（含非标准 PC-1 置换与 16 位 UTF-16 块展开）。
 */
public final class JluCasDesCipher {

    private static final char[] HEX = "0123456789ABCDEF".toCharArray();
    private static final int[] KEY_SHIFTS = {1, 1, 2, 2, 2, 2, 2, 2, 1, 2, 2, 2, 2, 2, 2, 1};
    private static final int[][] IP_PAIRS = {{1, 0}, {3, 2}, {5, 4}, {7, 6}};

    private static final int[] PC2 = {
            13, 16, 10, 23, 0, 4, 2, 27,
            14, 5, 20, 9, 22, 18, 11, 3,
            25, 7, 15, 6, 26, 19, 12, 1,
            40, 51, 30, 36, 46, 54, 29, 39,
            50, 44, 32, 47, 43, 48, 38, 55,
            33, 52, 45, 41, 49, 35, 28, 31
    };

    private static final int[] P_BOX = {
            15, 6, 19, 20, 28, 11, 27, 16,
            0, 14, 22, 25, 4, 17, 30, 9,
            1, 7, 23, 13, 31, 26, 2, 8,
            18, 12, 29, 5, 21, 10, 3, 24
    };

    private static final int[] FP_BOX = {
            39, 7, 47, 15, 55, 23, 63, 31,
            38, 6, 46, 14, 54, 22, 62, 30,
            37, 5, 45, 13, 53, 21, 61, 29,
            36, 4, 44, 12, 52, 20, 60, 28,
            35, 3, 43, 11, 51, 19, 59, 27,
            34, 2, 42, 10, 50, 18, 58, 26,
            33, 1, 41, 9, 49, 17, 57, 25,
            32, 0, 40, 8, 48, 16, 56, 24
    };

    private static final int[][][] S_BOX = {
            {
                    {14, 4, 13, 1, 2, 15, 11, 8, 3, 10, 6, 12, 5, 9, 0, 7},
                    {0, 15, 7, 4, 14, 2, 13, 1, 10, 6, 12, 11, 9, 5, 3, 8},
                    {4, 1, 14, 8, 13, 6, 2, 11, 15, 12, 9, 7, 3, 10, 5, 0},
                    {15, 12, 8, 2, 4, 9, 1, 7, 5, 11, 3, 14, 10, 0, 6, 13}
            },
            {
                    {15, 1, 8, 14, 6, 11, 3, 4, 9, 7, 2, 13, 12, 0, 5, 10},
                    {3, 13, 4, 7, 15, 2, 8, 14, 12, 0, 1, 10, 6, 9, 11, 5},
                    {0, 14, 7, 11, 10, 4, 13, 1, 5, 8, 12, 6, 9, 3, 2, 15},
                    {13, 8, 10, 1, 3, 15, 4, 2, 11, 6, 7, 12, 0, 5, 14, 9}
            },
            {
                    {10, 0, 9, 14, 6, 3, 15, 5, 1, 13, 12, 7, 11, 4, 2, 8},
                    {13, 7, 0, 9, 3, 4, 6, 10, 2, 8, 5, 14, 12, 11, 15, 1},
                    {13, 6, 4, 9, 8, 15, 3, 0, 11, 1, 2, 12, 5, 10, 14, 7},
                    {1, 10, 13, 0, 6, 9, 8, 7, 4, 15, 14, 3, 11, 5, 2, 12}
            },
            {
                    {7, 13, 14, 3, 0, 6, 9, 10, 1, 2, 8, 5, 11, 12, 4, 15},
                    {13, 8, 11, 5, 6, 15, 0, 3, 4, 7, 2, 12, 1, 10, 14, 9},
                    {10, 6, 9, 0, 12, 11, 7, 13, 15, 1, 3, 14, 5, 2, 8, 4},
                    {3, 15, 0, 6, 10, 1, 13, 8, 9, 4, 5, 11, 12, 7, 2, 14}
            },
            {
                    {2, 12, 4, 1, 7, 10, 11, 6, 8, 5, 3, 15, 13, 0, 14, 9},
                    {14, 11, 2, 12, 4, 7, 13, 1, 5, 0, 15, 10, 3, 9, 8, 6},
                    {4, 2, 1, 11, 10, 13, 7, 8, 15, 9, 12, 5, 6, 3, 0, 14},
                    {11, 8, 12, 7, 1, 14, 2, 13, 6, 15, 0, 9, 10, 4, 5, 3}
            },
            {
                    {12, 1, 10, 15, 9, 2, 6, 8, 0, 13, 3, 4, 14, 7, 5, 11},
                    {10, 15, 4, 2, 7, 12, 9, 5, 6, 1, 13, 14, 0, 11, 3, 8},
                    {9, 14, 15, 5, 2, 8, 12, 3, 7, 0, 4, 10, 1, 13, 11, 6},
                    {4, 3, 2, 12, 9, 5, 15, 10, 11, 14, 1, 7, 6, 0, 8, 13}
            },
            {
                    {4, 11, 2, 14, 15, 0, 8, 13, 3, 12, 9, 7, 5, 10, 6, 1},
                    {13, 0, 11, 7, 4, 9, 1, 10, 14, 3, 5, 12, 2, 15, 8, 6},
                    {1, 4, 11, 13, 12, 3, 7, 14, 10, 15, 6, 8, 0, 5, 9, 2},
                    {6, 11, 13, 8, 1, 4, 10, 7, 9, 5, 0, 15, 14, 2, 3, 12}
            },
            {
                    {13, 2, 8, 4, 6, 15, 11, 1, 10, 9, 3, 14, 5, 0, 12, 7},
                    {1, 15, 13, 8, 10, 3, 7, 4, 12, 5, 6, 11, 0, 14, 9, 2},
                    {7, 11, 4, 1, 9, 12, 14, 2, 0, 6, 10, 13, 15, 3, 5, 8},
                    {2, 1, 14, 7, 4, 10, 8, 13, 15, 12, 9, 0, 3, 5, 6, 11}
            }
    };

    private JluCasDesCipher() {
    }

    public static String encrypt(String data, String firstKey, String secondKey, String thirdKey) {
        if (data == null || data.isEmpty()) {
            return "";
        }
        List<int[]> firstKeyBytes = getKeyBytes(firstKey);
        List<int[]> secondKeyBytes = getKeyBytes(secondKey);
        List<int[]> thirdKeyBytes = getKeyBytes(thirdKey);

        StringBuilder result = new StringBuilder((data.length() + 3) / 4 * 16);
        for (int offset = 0; offset < data.length(); offset += 4) {
            int end = Math.min(offset + 4, data.length());
            int[] tempBt = strToBt(data.substring(offset, end));
            for (int[] key : firstKeyBytes) {
                tempBt = enc(tempBt, key);
            }
            for (int[] key : secondKeyBytes) {
                tempBt = enc(tempBt, key);
            }
            for (int[] key : thirdKeyBytes) {
                tempBt = enc(tempBt, key);
            }
            result.append(bt64ToHex(tempBt));
        }
        return result.toString();
    }

    static List<int[]> getKeyBytes(String key) {
        if (key == null || key.isEmpty()) {
            return List.of();
        }
        List<int[]> keyBytes = new ArrayList<>((key.length() + 3) / 4);
        for (int offset = 0; offset < key.length(); offset += 4) {
            int end = Math.min(offset + 4, key.length());
            keyBytes.add(strToBt(key.substring(offset, end)));
        }
        return keyBytes;
    }

    static int[] strToBt(String str) {
        int[] bt = new int[64];
        int length = Math.min(str.length(), 4);
        for (int i = 0; i < length; i++) {
            int ch = str.charAt(i);
            for (int j = 0; j < 16; j++) {
                bt[16 * i + j] = (ch >>> (15 - j)) & 1;
            }
        }
        return bt;
    }

    static int[][] generateKeys(int[] keyByte) {
        int[] key = new int[56];
        for (int i = 0; i < 7; i++) {
            for (int j = 0, k = 7; j < 8; j++, k--) {
                key[i * 8 + j] = keyByte[8 * k + i];
            }
        }

        int[][] keys = new int[16][48];
        for (int round = 0; round < 16; round++) {
            rotateLeft(key, 0, 28, KEY_SHIFTS[round]);
            rotateLeft(key, 28, 28, KEY_SHIFTS[round]);
            for (int m = 0; m < 48; m++) {
                keys[round][m] = key[PC2[m]];
            }
        }
        return keys;
    }

    private static void rotateLeft(int[] array, int start, int length, int shift) {
        int[] saved = new int[shift];
        System.arraycopy(array, start, saved, 0, shift);
        System.arraycopy(array, start + shift, array, start, length - shift);
        System.arraycopy(saved, 0, array, start + length - shift, shift);
    }

    static int[] initPermute(int[] data) {
        int[] ip = new int[64];
        for (int i = 0; i < 4; i++) {
            for (int j = 7, k = 0; j >= 0; j--, k++) {
                ip[i * 8 + k] = data[j * 8 + IP_PAIRS[i][0]];
                ip[i * 8 + k + 32] = data[j * 8 + IP_PAIRS[i][1]];
            }
        }
        return ip;
    }

    static int[] expandPermute(int[] right) {
        int[] ep = new int[48];
        for (int i = 0; i < 8; i++) {
            ep[i * 6] = i == 0 ? right[31] : right[i * 4 - 1];
            ep[i * 6 + 1] = right[i * 4];
            ep[i * 6 + 2] = right[i * 4 + 1];
            ep[i * 6 + 3] = right[i * 4 + 2];
            ep[i * 6 + 4] = right[i * 4 + 3];
            ep[i * 6 + 5] = i == 7 ? right[0] : right[i * 4 + 4];
        }
        return ep;
    }

    static int[] sBoxPermute(int[] expanded) {
        int[] out = new int[32];
        for (int m = 0; m < 8; m++) {
            int row = expanded[m * 6] * 2 + expanded[m * 6 + 5];
            int col = expanded[m * 6 + 1] * 8 + expanded[m * 6 + 2] * 4
                    + expanded[m * 6 + 3] * 2 + expanded[m * 6 + 4];
            int value = S_BOX[m][row][col];
            out[m * 4] = (value >>> 3) & 1;
            out[m * 4 + 1] = (value >>> 2) & 1;
            out[m * 4 + 2] = (value >>> 1) & 1;
            out[m * 4 + 3] = value & 1;
        }
        return out;
    }

    static int[] pPermute(int[] sBox) {
        int[] out = new int[32];
        for (int i = 0; i < 32; i++) {
            out[i] = sBox[P_BOX[i]];
        }
        return out;
    }

    static int[] finallyPermute(int[] end) {
        int[] out = new int[64];
        for (int i = 0; i < 64; i++) {
            out[i] = end[FP_BOX[i]];
        }
        return out;
    }

    static int[] xor(int[] left, int[] right) {
        int[] out = new int[left.length];
        for (int i = 0; i < left.length; i++) {
            out[i] = left[i] ^ right[i];
        }
        return out;
    }

    static int[] enc(int[] data64, int[] key64) {
        int[][] keys = generateKeys(key64);
        int[] ip = initPermute(data64);
        int[] ipLeft = new int[32];
        int[] ipRight = new int[32];
        System.arraycopy(ip, 0, ipLeft, 0, 32);
        System.arraycopy(ip, 32, ipRight, 0, 32);

        for (int round = 0; round < 16; round++) {
            int[] prevLeft = ipLeft;
            int[] prevRight = ipRight;
            ipLeft = prevRight;
            int[] expanded = expandPermute(prevRight);
            int[] xored = xor(expanded, keys[round]);
            int[] sBox = sBoxPermute(xored);
            int[] p = pPermute(sBox);
            ipRight = xor(p, prevLeft);
        }

        int[] finalData = new int[64];
        System.arraycopy(ipRight, 0, finalData, 0, 32);
        System.arraycopy(ipLeft, 0, finalData, 32, 32);
        return finallyPermute(finalData);
    }

    static String bt64ToHex(int[] byteData) {
        char[] out = new char[16];
        for (int i = 0; i < 16; i++) {
            int nibble = (byteData[i * 4] << 3)
                    | (byteData[i * 4 + 1] << 2)
                    | (byteData[i * 4 + 2] << 1)
                    | byteData[i * 4 + 3];
            out[i] = HEX[nibble];
        }
        return new String(out);
    }
}
