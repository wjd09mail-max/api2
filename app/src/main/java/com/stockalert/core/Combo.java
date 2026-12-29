package com.stockalert.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * 🔗 조합 감시식: 슬롯 번호(1~10)를 & | ^ ! ( ) 로 묶음.
 *  &  그리고(모두)      예) 1&2, 2&4&6
 *  |  또는(하나라도)    예) 1|3
 *  ^  XOR(딱 하나만)    예) 1^2  (1만 또는 2만, 둘 다는 아님) · 1^2^3 = 셋 중 딱 하나
 *  !  아님             예) 1&!5
 * 우선순위: ! > & > ^ > |   (괄호로 바꿀 수 있음)
 */
final class Combo {
    interface N {
        boolean ev(Set<Integer> on);
    }

    final String src;
    final N root;
    final Set<Integer> used = new TreeSet<>();
    private final List<String> tk = new ArrayList<>();
    private int p;
    private final int max;

    private Combo(String s, int max) {
        this.src = s;
        this.max = max;
        lex(s);
        if (tk.isEmpty()) throw new IllegalArgumentException("조합식이 비어 있습니다");
        root = or();
        if (p < tk.size()) throw new IllegalArgumentException("'" + tk.get(p) + "' 근처가 잘못됐습니다");
        if (used.size() < 1) throw new IllegalArgumentException("슬롯 번호가 없습니다");
    }

    static Combo parse(String s, int max) {
        return new Combo(s == null ? "" : s, max);
    }

    /** 오류 메시지 또는 null */
    static String check(String s, int max) {
        try {
            parse(s, max);
            return null;
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    /** 표시용 정규화: 1 and not 2 → 1&!2 */
    static String norm(String s) {
        return words(s == null ? "" : s).replaceAll("\\s+", "").replaceAll("[+*,]", "&");
    }

    private static String words(String s) {
        return s.toLowerCase().replace("그리고", "&").replace("또는", "|").replace("아님", "!")
                .replace("xor", "^").replace("and", "&").replace("or", "|").replace("not", "!")
                .replace("&&", "&").replace("||", "|").replace("＆", "&").replace("，", ",");
    }

    private void lex(String s) {
        String t = words(s);
        int i = 0;
        while (i < t.length()) {
            char c = t.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
            } else if (Character.isDigit(c)) {
                int j = i;
                while (j < t.length() && Character.isDigit(t.charAt(j))) j++;
                tk.add(t.substring(i, j));
                i = j;
            } else if ("&|^!()".indexOf(c) >= 0) {
                tk.add(String.valueOf(c));
                i++;
            } else if (c == '+' || c == '*' || c == ',') {
                tk.add("&");                         // 1+2, 1*2, 1,2 → 그리고
                i++;
            } else {
                throw new IllegalArgumentException("'" + c + "' 는 쓸 수 없습니다 (숫자와 & | ^ ! 괄호만)");
            }
        }
    }

    private String peek() {
        return p < tk.size() ? tk.get(p) : null;
    }

    private N or() {
        final List<N> a = new ArrayList<>();
        a.add(xor());
        while ("|".equals(peek())) {
            p++;
            a.add(xor());
        }
        if (a.size() == 1) return a.get(0);
        return on -> {
            for (N n : a) if (n.ev(on)) return true;
            return false;
        };
    }

    private N xor() {
        final List<N> a = new ArrayList<>();
        a.add(and());
        while ("^".equals(peek())) {
            p++;
            a.add(and());
        }
        if (a.size() == 1) return a.get(0);
        return on -> {                                // 딱 하나만 참
            int k = 0;
            for (N n : a) if (n.ev(on)) k++;
            return k == 1;
        };
    }

    private N and() {
        final List<N> a = new ArrayList<>();
        a.add(un());
        while ("&".equals(peek())) {
            p++;
            a.add(un());
        }
        if (a.size() == 1) return a.get(0);
        return on -> {
            for (N n : a) if (!n.ev(on)) return false;
            return true;
        };
    }

    private N un() {
        String t = peek();
        if (t == null) throw new IllegalArgumentException("조합식이 중간에 끝났습니다");
        p++;
        if ("!".equals(t)) {
            final N x = un();
            return on -> !x.ev(on);
        }
        if ("(".equals(t)) {
            N x = or();
            if (!")".equals(peek())) throw new IllegalArgumentException("괄호 ')' 가 빠졌습니다");
            p++;
            return x;
        }
        if (Character.isDigit(t.charAt(0))) {
            final int n = Integer.parseInt(t);
            if (n < 1 || n > max) throw new IllegalArgumentException("슬롯 " + n + " 은 없습니다 (1~" + max + ")");
            used.add(n);
            return on -> on.contains(n);
        }
        throw new IllegalArgumentException("'" + t + "' 근처가 잘못됐습니다");
    }

    boolean ev(Set<Integer> on) {
        return root.ev(on);
    }

    /** 사람이 읽는 설명 */
    String explain() {
        return src.replaceAll("\\s+", "");
    }
}
