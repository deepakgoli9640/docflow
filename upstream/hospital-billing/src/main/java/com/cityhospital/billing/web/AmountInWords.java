package com.cityhospital.billing.web;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** "Rupees Twelve Thousand Five Hundred and Paise Fifty Only": the Indian numbering used on receipts. */
public final class AmountInWords {

    private static final String[] ONES = {"", "One", "Two", "Three", "Four", "Five", "Six", "Seven", "Eight", "Nine",
            "Ten", "Eleven", "Twelve", "Thirteen", "Fourteen", "Fifteen", "Sixteen", "Seventeen", "Eighteen", "Nineteen"};
    private static final String[] TENS = {"", "", "Twenty", "Thirty", "Forty", "Fifty", "Sixty", "Seventy", "Eighty",
            "Ninety"};

    private AmountInWords() {
    }

    public static String rupees(BigDecimal amount) {
        BigDecimal a = amount.setScale(2, RoundingMode.HALF_UP);
        long rupees = a.longValue();
        int paise = a.remainder(BigDecimal.ONE).movePointRight(2).intValue();
        StringBuilder sb = new StringBuilder("Rupees ").append(rupees == 0 ? "Zero" : words(rupees));
        if (paise > 0) {
            sb.append(" and Paise ").append(words(paise));
        }
        return sb.append(" Only").toString();
    }

    /** 12,34,567.00: Indian digit grouping (thousand, lakh, crore), as printed on hospital bills. */
    public static String grouped(BigDecimal amount) {
        BigDecimal a = amount.setScale(2, RoundingMode.HALF_UP);
        String plain = a.abs().toPlainString();
        String whole = plain.substring(0, plain.indexOf('.'));
        if (whole.length() > 3) {
            String rest = whole.substring(0, whole.length() - 3);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < rest.length(); i++) {
                if (i > 0 && (rest.length() - i) % 2 == 0) {
                    sb.append(',');
                }
                sb.append(rest.charAt(i));
            }
            whole = sb + "," + whole.substring(whole.length() - 3);
        }
        return (a.signum() < 0 ? "-" : "") + whole + plain.substring(plain.indexOf('.'));
    }

    static String words(long n) {
        StringBuilder sb = new StringBuilder();
        long crore = n / 10_000_000;
        n %= 10_000_000;
        long lakh = n / 100_000;
        n %= 100_000;
        long thousand = n / 1000;
        n %= 1000;
        long hundred = n / 100;
        n %= 100;
        if (crore > 0) {
            sb.append(words(crore)).append(" Crore ");
        }
        if (lakh > 0) {
            sb.append(below100(lakh)).append(" Lakh ");
        }
        if (thousand > 0) {
            sb.append(below100(thousand)).append(" Thousand ");
        }
        if (hundred > 0) {
            sb.append(ONES[(int) hundred]).append(" Hundred ");
        }
        if (n > 0) {
            sb.append(below100(n));
        }
        return sb.toString().trim();
    }

    private static String below100(long n) {
        return n < 20 ? ONES[(int) n] : TENS[(int) (n / 10)] + (n % 10 == 0 ? "" : " " + ONES[(int) (n % 10)]);
    }
}
