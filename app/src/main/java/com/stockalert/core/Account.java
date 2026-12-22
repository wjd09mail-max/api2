package com.stockalert.core;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 계좌현황 (키움 앱 '국내잔고' / '당일매매' 화면과 같은 내용)
 *  - 잔고: kt00018 계좌평가잔고내역요청  POST /api/dostk/acnt
 *  - 예수금: kt00001 예수금상세현황요청
 *  - 실현손익: ka10074 일자별실현손익요청 (당일)
 *  - 당일매매: ka10170 당일매매일지요청
 * 조회 전용 — 주문은 하지 않습니다.
 */
public final class Account {
    private final Store cfg;
    private final Engine eng;
    private Engine.Rest own;          // 감시 시작 전에도 조회할 수 있게 별도 연결
    private String ownKey = "";

    public Account(Store cfg, Engine eng) {
        this.cfg = cfg;
        this.eng = eng;
    }

    synchronized Engine.Rest restForQuery() throws Exception {
        Engine.Rest r = eng.rest();
        if (r != null && eng.running) return r;
        String ak = cfg.str("kiwoom", "appkey"), sk = cfg.str("kiwoom", "secretkey");
        if (ak.isEmpty() || sk.isEmpty()) throw new Exception("키움 App Key / Secret Key 를 먼저 입력하세요");
        boolean mock = cfg.bool("kiwoom", "mock");
        String key = ak + "|" + sk + "|" + mock;
        if (own == null || !key.equals(ownKey)) {
            own = new Engine.Rest(ak, sk, mock);
            ownKey = key;
        }
        return own;
    }

    static long n(Object o) {
        String s = Json.s(o).trim().replace(",", "");
        if (s.isEmpty()) return 0;
        try {
            return Math.round(Double.parseDouble(s));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static double r(Object o) {
        String s = Json.s(o).trim().replace(",", "").replace("%", "");
        if (s.isEmpty()) return 0;
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** 키움은 일부 값에 부호(+/-)를 붙이거나 0으로 채워 보냄 → 금액은 절대값, 손익은 부호 유지 */
    private static boolean ok(Map<String, Object> m) {
        return "0".equals(Json.s(m.get("return_code")).trim());
    }

    private static String err(Map<String, Object> m) {
        String s = Json.s(m.get("return_msg")).trim();
        return s.isEmpty() ? "응답 없음 (서버/IP 등록 확인)" : s;
    }

    private static String today() {
        if (Mkt.US) return Mkt.day();
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd", Locale.KOREA);
        f.setTimeZone(Trader.KST);
        return f.format(new Date());
    }

    static double d(Object o) {
        String s = Json.s(o).trim().replace(",", "").replace("%", "");
        if (s.isEmpty()) return 0;
        try {
            return Double.parseDouble(s.replace("+", ""));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** 미국 잔고: ust21070 잔고 + ust21110 예수금(USD) + ust21630 당일 실현손익 */
    private Object[] usBalance() {
        try {
            Engine.Rest rest = restForQuery();
            Map<String, Object> js = Trader.usBalance(rest);
            if (!ok(js)) return new Object[]{false, "잔고 조회 실패: " + err(js)};
            List<Object> rows = new ArrayList<>();
            double sumPur = 0, sumEv = 0, sumPl = 0;
            for (Object o : Json.arr(js.get("acnt_evlt_remn_indv_tot"))) {
                Map<String, Object> m = Json.obj(o);
                String code = Json.s(m.get("stk_cd"));
                double qty = Math.abs(d(m.get("rmnd_qty")));
                if (code.isEmpty() || qty <= 0) continue;
                double avg = Math.abs(d(m.get("pur_pric"))), cur = Math.abs(d(m.get("cur_prc")));
                double pur = Math.abs(d(m.get("pur_amt")));
                if (pur == 0) pur = avg * qty;
                double ev = Math.abs(d(m.get("evlt_amt")));
                if (ev == 0) ev = cur * qty;
                double pl = Json.s(m.get("evltv_prft")).isEmpty() ? ev - pur : d(m.get("evltv_prft"));
                if (pl == 0 && ev != pur) pl = ev - pur;
                double rate = pur > 0 ? pl * 100 / pur : 0;
                sumPur += pur;
                sumEv += ev;
                sumPl += pl;
                rows.add(Json.map("code", code, "name", Json.s(m.get("stk_nm")), "qty", qty, "avail", Math.abs(d(m.get("trde_able_qty"))),
                        "avg", avg, "cur", cur, "pur", pur, "eval", ev, "pl", pl, "rate", rate, "weight", 0.0, "ex", Mkt.ex(code)));
            }
            double totPur = Math.abs(d(js.get("tot_prch_amt"))), totEv = Math.abs(d(js.get("tot_evlt_amt")));
            double totPl = Json.s(js.get("tot_pl_amt")).trim().isEmpty() ? sumPl : d(js.get("tot_pl_amt"));
            if (totPur == 0) totPur = sumPur;
            if (totEv == 0) totEv = sumEv;
            if (totPl == 0) totPl = totEv - totPur;
            double totRate = totPur > 0 ? totPl * 100 / totPur : 0;
            Map<String, Object> dep = Json.map();
            double cash = 0;
            try {
                Map<String, Object> dd = rest.call("ust21110", "/api/us/acnt", Json.map());
                if (ok(dd)) for (Object o : Json.arr(dd.get("result_list"))) {
                    Map<String, Object> m = Json.obj(o);
                    if (!"USD".equalsIgnoreCase(Json.s(m.get("crnc_code")).trim())) continue;
                    cash = Math.abs(d(m.get("fc_entra")));
                    dep.put("entr", cash);
                    dep.put("order", Math.abs(d(m.get("fc_ord_alowa"))));
                    dep.put("withdraw", Math.abs(d(m.get("fc_pymn_alowa"))));
                }
            } catch (Exception ignored) {
            }
            Object realized = null;
            try {
                Map<String, Object> dd = rest.call("ust21630", "/api/us/acnt", Json.map("stex_tp", "", "stk_cd", "", "fc_krw_tp", "0"));
                if (ok(dd)) realized = d(dd.get("tot_tdy_pl_amt"));
            } catch (Exception ignored) {
            }
            if (realized == null && js.containsKey("tdy_pl_amt")) realized = d(js.get("tdy_pl_amt"));
            Map<String, Object> sum = Json.map("pur", totPur, "eval", totEv, "pl", totPl, "rate", totRate,
                    "asset", totEv + cash, "realized", realized, "count", (double) rows.size(),
                    "krw_eval", Math.abs(d(js.get("tot_evlt_amt_krw"))));
            return new Object[]{true, "잔고 " + rows.size() + "종목",
                    Json.map("summary", sum, "deposit", dep, "rows", rows, "time", Trader.hms(), "mock", cfg.bool("kiwoom", "mock"), "usd", true)};
        } catch (Exception e) {
            return new Object[]{false, "잔고 조회 오류: " + e.getMessage()};
        }
    }

    /** 미국 당일매매 ust21610 */
    private Object[] usDiary(String d, String kind) {
        try {
            Engine.Rest rest = restForQuery();
            Map<String, Object> js = rest.call("ust21610", "/api/us/acnt", Json.map("base_dt", d, "qry_tp", "1", "fc_krw_tp", "0"));
            if (!ok(js)) return new Object[]{false, "매매일지 조회 실패: " + err(js)};
            List<Object> rows = new ArrayList<>();
            double sSell = 0, sBuy = 0, sFee = 0, sPl = 0;
            for (Object o : Json.arr(js.get("result_list"))) {
                Map<String, Object> m = Json.obj(o);
                String code = Engine.cleanCode(m.get("stk_cd")), name = Json.s(m.get("stk_nm")).trim();
                if (code.isEmpty() && name.isEmpty()) continue;
                double sa = Math.abs(d(m.get("tdy_sell_amt"))), ba = Math.abs(d(m.get("tdy_buy_amt"))), fee = Math.abs(d(m.get("cmsn_altx"))), pl = d(m.get("pl_amt"));
                sSell += sa;
                sBuy += ba;
                sFee += fee;
                sPl += pl;
                rows.add(Json.map("code", code, "name", name.isEmpty() ? code : name,
                        "buy_avg", Math.abs(d(m.get("tdy_avg_buy_uv"))), "buy_qty", Math.abs(d(m.get("tdy_buyq"))),
                        "sell_avg", Math.abs(d(m.get("tdy_avg_sell_uv"))), "sell_qty", Math.abs(d(m.get("tdy_sellq"))),
                        "buy_amt", ba, "sell_amt", sa, "fee", fee, "pl", pl, "rate", d(m.get("pl_rt"))));
            }
            double sell = js.containsKey("tot_sell_amt") ? Math.abs(d(js.get("tot_sell_amt"))) : sSell;
            double buy = js.containsKey("tot_buy_amt") ? Math.abs(d(js.get("tot_buy_amt"))) : sBuy;
            double fee = js.containsKey("tot_cmsn_altx") ? Math.abs(d(js.get("tot_cmsn_altx"))) : sFee;
            double pl = js.containsKey("tot_pl_amt") ? d(js.get("tot_pl_amt")) : sPl;
            double exct = js.containsKey("tot_exct_amt") ? d(js.get("tot_exct_amt")) : sell - buy - fee;
            Map<String, Object> sum = Json.map("sell", sell, "buy", buy, "fee", fee, "pl", pl, "rate", d(js.get("tot_pl_rt")),
                    "settle", exct, "count", (double) rows.size());
            return new Object[]{true, "매매일지 " + rows.size() + "종목",
                    Json.map("summary", sum, "rows", rows, "date", d, "kind", "all".equals(kind) ? "all" : "sell",
                            "time", Trader.hms(), "mock", cfg.bool("kiwoom", "mock"), "usd", true)};
        } catch (Exception e) {
            return new Object[]{false, "매매일지 조회 오류: " + e.getMessage()};
        }
    }

    /** 국내잔고 */
    public Object[] balance() {
        if (Mkt.US) return usBalance();
        try {
            Engine.Rest rest = restForQuery();
            Map<String, Object> js = rest.call("kt00018", "/api/dostk/acnt", Json.map("qry_tp", "1", "dmst_stex_tp", "KRX"));
            if (!ok(js)) return new Object[]{false, "잔고 조회 실패: " + err(js)};
            List<Object> rows = new ArrayList<>();
            long sumPur = 0, sumEv = 0, sumPl = 0;
            for (Object o : Json.arr(js.get("acnt_evlt_remn_indv_tot"))) {
                Map<String, Object> m = Json.obj(o);
                String code = Engine.cleanCode(m.get("stk_cd"));
                long qty = Math.abs(n(m.get("rmnd_qty")));
                if (code.isEmpty() || qty <= 0) continue;
                long avg = Math.abs(n(m.get("pur_pric")));
                long cur = Math.abs(n(m.get("cur_prc")));
                long pur = Math.abs(n(m.get("pur_amt")));
                if (pur == 0) pur = avg * qty;
                long ev = Math.abs(n(m.get("evlt_amt")));
                if (ev == 0) ev = cur * qty;
                String plRaw = Json.s(m.get("evltv_prft")).trim();
                long pl = plRaw.isEmpty() ? ev - pur : n(plRaw);
                double rate = m.containsKey("prft_rt") ? r(m.get("prft_rt")) : (pur > 0 ? pl * 100.0 / pur : 0);
                sumPur += pur;
                sumEv += ev;
                sumPl += pl;
                rows.add(Json.map("code", code, "name", Json.s(m.get("stk_nm")).trim(),
                        "qty", (double) qty, "avail", (double) Math.abs(n(m.get("trde_able_qty"))),
                        "avg", (double) avg, "cur", (double) cur, "pur", (double) pur, "eval", (double) ev,
                        "pl", (double) pl, "rate", rate, "weight", r(m.get("poss_rt"))));
            }
            long totPur = Math.abs(n(js.get("tot_pur_amt")));
            long totEv = Math.abs(n(js.get("tot_evlt_amt")));
            String tpl = Json.s(js.get("tot_evlt_pl")).trim();
            long totPl = tpl.isEmpty() ? sumPl : n(tpl);
            if (totPur == 0) totPur = sumPur;
            if (totEv == 0) totEv = sumEv;
            double totRate = js.containsKey("tot_prft_rt") ? r(js.get("tot_prft_rt")) : (totPur > 0 ? totPl * 100.0 / totPur : 0);
            long asset = Math.abs(n(js.get("prsm_dpst_aset_amt")));

            // 예수금 (실패해도 잔고는 보여줌)
            Map<String, Object> dep = Json.map();
            try {
                Map<String, Object> d = rest.call("kt00001", "/api/dostk/acnt", Json.map("qry_tp", "3"));
                if (ok(d)) {
                    dep.put("entr", (double) n(d.get("entr")));
                    dep.put("d2", (double) n(d.get("d2_entra")));
                    dep.put("order", (double) n(d.get("ord_alow_amt")));
                    dep.put("withdraw", (double) n(d.get("pymn_alow_amt")));
                }
            } catch (Exception ignored) {
            }

            // 당일 실현손익
            Object realized = null;
            try {
                String t = today();
                Map<String, Object> d = rest.call("ka10074", "/api/dostk/acnt", Json.map("stex_tp", "0", "strt_dt", t, "end_dt", t));
                if (ok(d) && d.containsKey("rlzt_pl")) realized = (double) n(d.get("rlzt_pl"));
            } catch (Exception ignored) {
            }

            Map<String, Object> sum = Json.map("pur", (double) totPur, "eval", (double) totEv, "pl", (double) totPl,
                    "rate", totRate, "asset", (double) asset, "realized", realized, "count", (double) rows.size());
            return new Object[]{true, "잔고 " + rows.size() + "종목",
                    Json.map("summary", sum, "deposit", dep, "rows", rows, "time", Trader.hms(),
                            "mock", cfg.bool("kiwoom", "mock"))};
        } catch (Exception e) {
            return new Object[]{false, "잔고 조회 오류: " + e.getMessage()};
        }
    }

    /**
     * 당일매매 (매매일지)
     * @param date YYYYMMDD (빈값=오늘)
     * @param kind "sell"=당일매도(손익), "all"=당일매수+매도
     */
    public Object[] diary(String date, String kind) {
        try {
            String d = date == null ? "" : date.replace("-", "").trim();
            if (d.isEmpty()) d = today();
            if (!d.matches("\\d{8}")) return new Object[]{false, "날짜 형식이 올바르지 않습니다"};
            if (Mkt.US) return usDiary(d, kind);
            Engine.Rest rest = restForQuery();
            Map<String, Object> js = rest.call("ka10170", "/api/dostk/acnt",
                    Json.map("base_dt", d, "ottks_tp", "all".equals(kind) ? "1" : "2", "ch_crd_tp", "0"));
            if (!ok(js)) return new Object[]{false, "매매일지 조회 실패: " + err(js)};
            List<Object> rows = new ArrayList<>();
            long sSell = 0, sBuy = 0, sFee = 0, sPl = 0;
            for (Object o : Json.arr(js.get("tdy_trde_diary"))) {
                Map<String, Object> m = Json.obj(o);
                String name = Json.s(m.get("stk_nm")).trim();
                String code = Engine.cleanCode(m.get("stk_cd"));
                if (name.isEmpty() && code.isEmpty()) continue;
                long sellAmt = Math.abs(n(m.get("sell_amt"))), buyAmt = Math.abs(n(m.get("buy_amt")));
                long fee = Math.abs(n(m.get("cmsn_alm_tax")));
                long pl = n(m.get("pl_amt"));
                sSell += sellAmt;
                sBuy += buyAmt;
                sFee += fee;
                sPl += pl;
                rows.add(Json.map("code", code, "name", name.isEmpty() ? code : name,
                        "buy_avg", (double) Math.abs(n(m.get("buy_avg_pric"))), "buy_qty", (double) Math.abs(n(m.get("buy_qty"))),
                        "sell_avg", (double) Math.abs(n(m.get("sel_avg_pric"))), "sell_qty", (double) Math.abs(n(m.get("sell_qty"))),
                        "buy_amt", (double) buyAmt, "sell_amt", (double) sellAmt, "fee", (double) fee,
                        "pl", (double) pl, "rate", r(m.get("prft_rt"))));
            }
            long sell = js.containsKey("tot_sell_amt") ? Math.abs(n(js.get("tot_sell_amt"))) : sSell;
            long buy = js.containsKey("tot_buy_amt") ? Math.abs(n(js.get("tot_buy_amt"))) : sBuy;
            long fee = js.containsKey("tot_cmsn_tax") ? Math.abs(n(js.get("tot_cmsn_tax"))) : sFee;
            long pl = js.containsKey("tot_pl_amt") ? n(js.get("tot_pl_amt")) : sPl;
            long exct = js.containsKey("tot_exct_amt") ? n(js.get("tot_exct_amt")) : sell - buy - fee;
            double rate = js.containsKey("tot_prft_rt") ? r(js.get("tot_prft_rt")) : 0;
            Map<String, Object> sum = Json.map("sell", (double) sell, "buy", (double) buy, "fee", (double) fee,
                    "pl", (double) pl, "rate", rate, "settle", (double) exct, "count", (double) rows.size());
            return new Object[]{true, "매매일지 " + rows.size() + "종목",
                    Json.map("summary", sum, "rows", rows, "date", d, "kind", "all".equals(kind) ? "all" : "sell",
                            "time", Trader.hms(), "mock", cfg.bool("kiwoom", "mock"))};
        } catch (Exception e) {
            return new Object[]{false, "매매일지 조회 오류: " + e.getMessage()};
        }
    }
}
