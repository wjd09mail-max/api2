package com.stockalert.core;

import com.stockalert.core.Store.Logx;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 📖 스토리(시나리오) 매매
 * 조건식 편입(또는 직접 추가) → 단계1 → 단계2 → … 를 차례로 실행합니다.
 * 각 단계는 '매수' 또는 '매도' 하나이고, 조건 여러 개를 '하나라도/모두' 로 묶습니다.
 * 예) 편입 → 편입가 −2% 매수 → 익절 3% 또는 손절 2% 매도 → 매도가 −3% 재매수 → 익절/손절/3분봉 음봉 2개 매도
 *
 * 설정: cfg trade.stories = [{id, name, enabled, slots:[조건식], max_stocks, amount, steps:[{kind, logic, timeout, qty_pct, amount, conds:[{t,...}]}]}]
 * 진행 상태: story.json (종목별 인스턴스)
 */
public final class Story {
    static final String[] BUY_T = {"now", "dip", "rise", "bull", "bear", "open", "hoga", "time", "prog"};
    static final String[] SELL_T = {"tp", "sl", "trail", "bear", "bull", "hoga", "time", "dip", "rise", "prog"};
    static final String[] BASES = {"entry", "buy", "sell", "avg", "first"};

    private final Store cfg;
    private final Engine eng;
    private final Trader tr;
    private final Kakao kakao;
    private final File file;
    private final Object lock = new Object();

    static final class Inst {
        String sid, code, name, cond, day;
        int step;
        long stepAt, created, buyAt;
        double entryPx, firstBuyPx, buyPx, sellPx, high, low, lastPx, openPx, stepPx;
        boolean done, pending;
        long pendingAt;
        String status = "";
        List<String> log = new ArrayList<>();
        Map<Integer, Boolean> candleOk = new HashMap<>();
        int buys, sells;
    }

    private final Map<String, Inst> inst = new LinkedHashMap<>();
    private final Set<String> active = java.util.concurrent.ConcurrentHashMap.newKeySet();   // 잠금 없이 읽는 '진행 중' 종목
    private volatile List<Map<String, Object>> cache = new ArrayList<>();

    public Story(Store cfg, Engine eng, Trader tr, Kakao kakao, File file) {
        this.cfg = cfg;
        this.eng = eng;
        this.tr = tr;
        this.kakao = kakao;
        this.file = file;
        reload();
        load();
        sync();
    }

    /** 설정이 바뀌면 호출 */
    public void reload() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : Json.arr(cfg.copy("trade").get("stories"))) out.add(Json.obj(o));
        cache = out;
    }

    private void sync() {
        Set<String> a = new HashSet<>();
        synchronized (lock) {
            for (Inst i : inst.values()) if (!i.done) a.add(i.code);
        }
        active.retainAll(a);
        active.addAll(a);
    }

    // ───────── 설정 ─────────
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> stories() {
        return cache;
    }

    Map<String, Object> storyOf(String id) {
        for (Map<String, Object> s : stories()) if (id.equals(Json.s(s.get("id")))) return s;
        return null;
    }

    static List<Map<String, Object>> steps(Map<String, Object> s) {
        List<Map<String, Object>> l = new ArrayList<>();
        for (Object o : Json.arr(s.get("steps"))) l.add(Json.obj(o));
        return l;
    }

    static List<Map<String, Object>> conds(Map<String, Object> step) {
        List<Map<String, Object>> l = new ArrayList<>();
        for (Object o : Json.arr(step.get("conds"))) l.add(Json.obj(o));
        return l;
    }

    /** 입력 검사 + 정리 → {ok, msg, story} */
    static Object[] clean(Map<String, Object> in) {
        String name = Json.s(in.get("name")).trim();
        if (name.isEmpty()) return new Object[]{false, "스토리 이름을 입력하세요"};
        if (name.length() > 30) name = name.substring(0, 30);
        List<Object> slots = new ArrayList<>();
        for (Object o : Json.arr(in.get("slots"))) if (!Json.s(o).trim().isEmpty()) slots.add(Json.s(o).trim());
        double maxs = Json.d(in.get("max_stocks"), 5), amt = Json.d(Json.s(in.get("amount")).replace(",", ""), 0);
        if (maxs < 1 || maxs > 30) return new Object[]{false, "동시 진행 종목 수는 1~30"};
        if (amt < 0) return new Object[]{false, "매수 금액이 올바르지 않습니다"};
        List<Object> st = new ArrayList<>();
        List<Object> raw = Json.arr(in.get("steps"));
        if (raw.isEmpty()) return new Object[]{false, "단계를 하나 이상 넣으세요"};
        if (raw.size() > 12) return new Object[]{false, "단계는 최대 12개"};
        int i = 0;
        for (Object o : raw) {
            i++;
            Map<String, Object> s = Json.obj(o);
            String kind = "sell".equals(Json.s(s.get("kind"))) ? "sell" : "buy";
            if (i == 1 && !"buy".equals(kind)) return new Object[]{false, "1단계는 매수여야 합니다"};
            List<Object> cs = new ArrayList<>();
            List<Object> rc = Json.arr(s.get("conds"));
            if (rc.isEmpty()) return new Object[]{false, i + "단계에 조건을 넣으세요"};
            if (rc.size() > 8) return new Object[]{false, i + "단계 조건은 최대 8개"};
            for (Object co : rc) {
                Map<String, Object> c = Json.obj(co);
                String t = Json.s(c.get("t"));
                List<String> ok = Arrays.asList("buy".equals(kind) ? BUY_T : SELL_T);
                if (!ok.contains(t)) return new Object[]{false, i + "단계: 알 수 없는 조건 '" + t + "'"};
                Map<String, Object> cc = Json.map("t", t);
                switch (t) {
                    case "dip":
                    case "rise":
                    case "tp":
                    case "sl":
                    case "trail": {
                        double pct = Json.d(Json.s(c.get("pct")), 0);
                        if (pct <= 0 || pct > 50) return new Object[]{false, i + "단계: % 는 0~50 사이"};
                        cc.put("pct", pct);
                        if ("dip".equals(t) || "rise".equals(t)) {
                            String b = Json.s(c.get("base"));
                            cc.put("base", Arrays.asList(BASES).contains(b) ? b : "entry");
                        }
                        break;
                    }
                    case "bull":
                    case "bear": {
                        int m = (int) Json.d(c.get("min"), 0), n = (int) Json.d(c.get("cnt"), 1);
                        if (!Candles.validScope(m)) return new Object[]{false, i + "단계: 분봉은 1/3/5/10/15/30/45/60"};
                        if (n < 1 || n > 10) return new Object[]{false, i + "단계: 봉 개수는 1~10"};
                        cc.put("min", (double) m);
                        cc.put("cnt", (double) n);
                        break;
                    }
                    case "hoga": {
                        int sd = (int) Json.d(c.get("side"), 1);
                        double mu = Json.d(Json.s(c.get("mult")), 0);
                        if (mu < 1 || mu > 50) return new Object[]{false, i + "단계: 호가 배수는 1~50"};
                        cc.put("side", sd == 2 ? 2.0 : 1.0);
                        cc.put("mult", mu);
                        break;
                    }
                    case "prog": {
                        int dr = (int) Json.d(c.get("dir"), 2), mn = (int) Json.d(c.get("min"), 5);
                        double qy = Json.d(Json.s(c.get("qty")).replace(",", ""), 0);
                        if (mn < 0 || mn > 120) return new Object[]{false, i + "단계: 프로그램 기간은 0~120분 (0=오늘 누적)"};
                        if (qy < 1) return new Object[]{false, i + "단계: 프로그램 수량은 1주 이상"};
                        cc.put("dir", dr == 1 ? 1.0 : 2.0);
                        cc.put("min", (double) mn);
                        cc.put("qty", qy);
                        break;
                    }
                    case "time": {
                        String at = Json.s(c.get("at")).trim();
                        if (!at.matches("\\d\\d:\\d\\d")) return new Object[]{false, i + "단계: 시각은 HH:MM"};
                        cc.put("at", at);
                        break;
                    }
                    default:
                }
                cs.add(cc);
            }
            double to = Json.d(s.get("timeout"), 0), qp = Json.d(s.get("qty_pct"), 100), sa = Json.d(Json.s(s.get("amount")).replace(",", ""), 0);
            if (qp <= 0 || qp > 100) qp = 100;
            st.add(Json.map("kind", kind, "logic", "all".equals(Json.s(s.get("logic"))) ? "all" : "any", "conds", cs,
                    "timeout", Math.max(0, to), "qty_pct", qp, "amount", Math.max(0, sa)));
        }
        String id = Json.s(in.get("id")).trim();
        if (id.isEmpty()) id = "s" + Long.toString(System.currentTimeMillis(), 36);
        return new Object[]{true, "", Json.map("id", id, "name", name, "enabled", Json.b(in.get("enabled")), "slots", slots,
                "max_stocks", maxs, "amount", amt, "steps", st)};
    }

    // ───────── 글로 설명 ─────────
    static String baseText(String b) {
        switch (b) {
            case "buy": return "직전 매수가";
            case "sell": return "직전 매도가";
            case "avg": return "평균 매입가";
            case "first": return "첫 매수가";
            default: return "편입가";
        }
    }

    static String condText(Map<String, Object> c) {
        String t = Json.s(c.get("t"));
        double pct = Json.d(c.get("pct"), 0);
        switch (t) {
            case "now": return "즉시";
            case "dip": return baseText(Json.s(c.get("base"))) + " 대비 −" + Engine.g(pct) + "%";
            case "rise": return baseText(Json.s(c.get("base"))) + " 대비 +" + Engine.g(pct) + "%";
            case "tp": return "익절 +" + Engine.g(pct) + "%";
            case "sl": return "손절 −" + Engine.g(pct) + "%";
            case "trail": return "고점 대비 −" + Engine.g(pct) + "% (트레일링)";
            case "bull":
            case "bear": {
                int n = (int) Json.d(c.get("cnt"), 1);
                return (int) Json.d(c.get("min"), 1) + "분봉 " + ("bull".equals(t) ? "양봉" : "음봉") + (n > 1 ? " " + n + "개 연속" : "");
            }
            case "open": return "시가(시작가) 도달";
            case "hoga": return "호가 " + Trader.hogaText((int) Json.d(c.get("side"), 1), Json.d(c.get("mult"), 0));
            case "time": return Json.s(c.get("at")) + " 이후";
            case "prog": return Program.condText((int) Json.d(c.get("dir"), 2), (int) Json.d(c.get("min"), 5), Json.d(c.get("qty"), 1));
            default: return t;
        }
    }

    static String stepText(Map<String, Object> s) {
        List<String> l = new ArrayList<>();
        for (Map<String, Object> c : conds(s)) l.add(condText(c));
        String j = "all".equals(Json.s(s.get("logic"))) ? " 그리고 " : " 또는 ";
        String k = "sell".equals(Json.s(s.get("kind"))) ? "매도" + (Json.d(s.get("qty_pct"), 100) < 100 ? " " + Engine.g(Json.d(s.get("qty_pct"), 100)) + "%" : "") : "매수";
        return k + ": " + String.join(j, l);
    }

    // ───────── 진행 ─────────
    public boolean owns(String code) {
        return active.contains(code);
    }

    private int activeCount(String sid) {
        int n = 0;
        for (Inst i : inst.values()) if (!i.done && sid.equals(i.sid)) n++;
        return n;
    }

    /** 조건식 편입 → 이 조건식을 쓰는 스토리가 있으면 시작 (true = 스토리가 맡음) */
    public boolean onEntry(String code, String cond, double price, String name) {
        Map<String, Object> st = null;
        for (Map<String, Object> s : stories()) {
            if (!Json.b(s.get("enabled"))) continue;
            for (Object o : Json.arr(s.get("slots")))
                if (cond.equals(Json.s(o))) {
                    st = s;
                    break;
                }
            if (st != null) break;
        }
        if (st == null) return false;
        String sid = Json.s(st.get("id"));
        synchronized (lock) {
            Inst old = inst.get(code);
            if (old != null && !old.done) return true;                 // 이미 진행 중
            if (activeCount(sid) >= (int) Json.d(st.get("max_stocks"), 5)) {
                Logx.add("📖 [" + Json.s(st.get("name")) + "] 진행 종목 수가 가득 차서 건너뜀: " + Trader.label(code, name));
                return true;
            }
        }
        start(st, code, name, cond, price, "[" + cond + "] 편입");
        return true;
    }

    /** 직접 종목을 스토리에 넣기 */
    public Object[] attach(String sid, String code, String name) {
        Map<String, Object> st = storyOf(sid);
        if (st == null) return new Object[]{false, "스토리를 찾을 수 없습니다"};
        synchronized (lock) {
            Inst old = inst.get(code);
            if (old != null && !old.done) return new Object[]{false, "이미 스토리 진행 중인 종목입니다"};
        }
        String nm = name == null || name.isEmpty() ? eng.nameOf(code) : name;
        start(st, code, nm, "직접 추가", eng.priceOf(code), "직접 추가");
        return new Object[]{true, "📖 [" + Json.s(st.get("name")) + "] 시작: " + Trader.label(code, nm)};
    }

    private void start(Map<String, Object> st, String code, String name, String cond, double price, String why) {
        Inst i = new Inst();
        i.sid = Json.s(st.get("id"));
        i.code = code;
        i.name = name == null || name.isEmpty() ? code : name;
        i.cond = cond;
        i.day = Trader.today();
        i.created = i.stepAt = System.currentTimeMillis();
        double p = price > 0 ? price : eng.priceOf(code);
        i.entryPx = i.lastPx = i.stepPx = p;
        // 이미 보유 중이면 매입가를 기준으로
        double[] pi = tr.posInfo(code);
        if (pi != null) {
            i.buyPx = i.firstBuyPx = pi[1];
            i.high = i.low = pi[2];
        }
        i.status = "1단계 대기";
        addLog(i, why + (p > 0 ? " · " + Engine.won(p) + "원" : ""));
        synchronized (lock) {
            inst.put(code, i);
        }
        active.add(code);
        eng.watchHeld(code, i.name);
        save();
        String sn = Json.s(st.get("name"));
        Logx.add("📖 [" + sn + "] 시작 " + Trader.label(code, i.name) + " (" + why + ")");
        kakao.push("📖 스토리 시작 [" + sn + "]\n" + Trader.label(code, i.name) + "\n" + why);
        evalNow(code);
    }

    public Object[] stop(String code) {
        Inst i;
        synchronized (lock) {
            i = inst.remove(code);
        }
        if (i == null) return new Object[]{false, "진행 중인 스토리가 없습니다"};
        save();
        Logx.add("📖 스토리 중단 " + Trader.label(code, i.name) + " (보유 주식은 그대로, 이제 일반 자동매도 설정을 따름)");
        return new Object[]{true, "스토리 중단 — 보유 주식은 그대로 두고 일반 매도 설정을 따릅니다"};
    }

    private static void addLog(Inst i, String s) {
        i.log.add(0, Trader.hms() + " " + s);
        while (i.log.size() > 20) i.log.remove(i.log.size() - 1);
    }

    public void onTick(String code, double p) {
        if (p <= 0) return;
        synchronized (lock) {
            Inst i = inst.get(code);
            if (i == null || i.done) return;
            i.lastPx = p;
            if (i.high <= 0 || p > i.high) i.high = p;
            if (i.low <= 0 || p < i.low) i.low = p;
            if (i.stepPx <= 0) i.stepPx = p;
            if (i.entryPx <= 0) i.entryPx = p;
        }
        evalNow(code);
    }

    public void onHoga(String code) {
        if (owns(code)) evalNow(code);
    }

    public void onCandle(String code, int min, List<Candles.Bar> bars) {
        synchronized (lock) {
            Inst i = inst.get(code);
            if (i == null || i.done) return;
            Map<String, Object> s = curStep(i);
            if (s == null) return;
            List<Map<String, Object>> cs = conds(s);
            for (int k = 0; k < cs.size(); k++) {
                Map<String, Object> c = cs.get(k);
                String t = Json.s(c.get("t"));
                if (!("bull".equals(t) || "bear".equals(t)) || (int) Json.d(c.get("min"), 0) != min) continue;
                int got = Candles.streak(bars, "bull".equals(t), Math.max(i.stepAt, Candles.todayAt(9, 0)));
                i.candleOk.put(k, got >= (int) Json.d(c.get("cnt"), 1));
            }
        }
        evalNow(code);
    }

    /** 1초마다: 시간 조건, 호가 지속, 단계 시간 초과, 날짜 변경 */
    public void tick(long now) {
        List<String> codes;
        synchronized (lock) {
            codes = new ArrayList<>(inst.keySet());
            String d = Trader.today();
            boolean ch = false;
            for (String c : codes) {
                Inst i = inst.get(c);
                if (i != null && !d.equals(i.day)) {
                    if (i.done || tr.posInfo(c) == null) {
                        inst.remove(c);
                        ch = true;
                    } else i.day = d;
                }
            }
            if (ch) save();
            codes = new ArrayList<>(inst.keySet());
        }
        for (String c : codes) evalNow(c);
    }

    public void onProgram(String code) {
        if (owns(code)) evalNow(code);
    }

    /** 프로그램 조건을 쓰는 진행 종목 */
    public Set<String> progCodes() {
        Set<String> out = new HashSet<>();
        synchronized (lock) {
            for (Inst i : inst.values()) {
                Map<String, Object> s = curStep(i);
                if (s == null) continue;
                for (Map<String, Object> c : conds(s)) if ("prog".equals(Json.s(c.get("t")))) out.add(i.code);
            }
        }
        return out;
    }

    public Set<String> hogaCodes() {
        Set<String> out = new HashSet<>();
        synchronized (lock) {
            for (Inst i : inst.values()) {
                Map<String, Object> s = curStep(i);
                if (s == null) continue;
                for (Map<String, Object> c : conds(s)) if ("hoga".equals(Json.s(c.get("t")))) out.add(i.code);
            }
        }
        return out;
    }

    /** "code|분" 목록 */
    public Set<String> candleNeeds() {
        Set<String> out = new HashSet<>();
        synchronized (lock) {
            for (Inst i : inst.values()) {
                Map<String, Object> s = curStep(i);
                if (s == null) continue;
                for (Map<String, Object> c : conds(s)) {
                    String t = Json.s(c.get("t"));
                    if ("bull".equals(t) || "bear".equals(t)) out.add(i.code + "|" + (int) Json.d(c.get("min"), 1));
                }
            }
        }
        return out;
    }

    private Map<String, Object> curStep(Inst i) {
        if (i.done) return null;
        Map<String, Object> st = storyOf(i.sid);
        if (st == null) return null;
        List<Map<String, Object>> ss = steps(st);
        return i.step < ss.size() ? ss.get(i.step) : null;
    }

    private double baseOf(Inst i, String b, double avg) {
        switch (b) {
            case "buy": return i.buyPx;
            case "sell": return i.sellPx;
            case "avg": return avg > 0 ? avg : i.buyPx;
            case "first": return i.firstBuyPx;
            default: return i.entryPx;
        }
    }

    /** 조건 하나 판정 (lock 보유) */
    private boolean condOk(Inst i, Map<String, Object> c, int idx, double[] pi, String kind) {
        String t = Json.s(c.get("t"));
        double p = i.lastPx > 0 ? i.lastPx : eng.priceOf(i.code);
        double avg = pi != null && pi[1] > 0 ? pi[1] : i.buyPx;
        double pct = Json.d(c.get("pct"), 0);
        switch (t) {
            case "now":
                return true;
            case "dip": {
                double b = baseOf(i, Json.s(c.get("base")), avg);
                return b > 0 && p > 0 && p <= b * (1 - pct / 100);
            }
            case "rise": {
                double b = baseOf(i, Json.s(c.get("base")), avg);
                return b > 0 && p > 0 && p >= b * (1 + pct / 100);
            }
            case "tp":
                return avg > 0 && p > 0 && (p / avg - 1) * 100 >= pct;
            case "sl":
                return avg > 0 && p > 0 && (p / avg - 1) * 100 <= -pct;
            case "trail":
                return i.high > 0 && p > 0 && (p / i.high - 1) * 100 <= -pct;
            case "bull":
            case "bear":
                return Boolean.TRUE.equals(i.candleOk.get(idx));
            case "open": {
                if (i.openPx <= 0) return false;
                return i.stepPx > i.openPx ? p <= i.openPx : p >= i.openPx;
            }
            case "hoga":
                return tr.hogaHeld("story|" + i.code + "|" + idx, i.code, (int) Json.d(c.get("side"), 1), Json.d(c.get("mult"), 0));
            case "time":
                return Trader.hhmm().compareTo(Json.s(c.get("at"))) >= 0;
            case "prog": {
                Program pg = tr.program;
                return pg != null && pg.check(i.code, (int) Json.d(c.get("dir"), 2), (int) Json.d(c.get("min"), 5), Json.d(c.get("qty"), 1)) != null;
            }
            default:
                return false;
        }
    }

    private void evalNow(String code) {
        Map<String, Object> st;
        Map<String, Object> step;
        String fire = null;
        boolean isBuy;
        double amount = 0, qtyPct = 100;
        Inst i;
        boolean needOpen = false;
        synchronized (lock) {
            i = inst.get(code);
            if (i == null || i.done) return;
            st = storyOf(i.sid);
            if (st == null) {
                i.done = true;
                i.status = "스토리가 삭제됨";
                return;
            }
            List<Map<String, Object>> ss = steps(st);
            if (i.step >= ss.size()) {
                finish(i, "모든 단계 완료");
                return;
            }
            step = ss.get(i.step);
            isBuy = !"sell".equals(Json.s(step.get("kind")));
            long now = System.currentTimeMillis();
            if (i.pending) {
                if (now - i.pendingAt < 20_000) return;              // 주문 처리 기다림
                i.pending = false;
            }
            double[] pi = tr.posInfo(code);
            // 매도 단계인데 주식이 없음 → 매수 체결 기다림 (최대 2분), 그 뒤엔 종료
            if (!isBuy && pi == null) {
                if (now - i.stepAt > 120_000 && i.sells > 0) {
                    finish(i, "보유 주식이 없어 종료");
                    return;
                }
                i.status = (i.step + 1) + "단계: 매수 체결 확인 중";
                return;
            }
            double to = Json.d(step.get("timeout"), 0);
            if (to > 0 && now - i.stepAt > to * 60_000) {
                if (isBuy) {
                    if (pi == null) {
                        finish(i, (i.step + 1) + "단계 매수 조건이 " + Engine.g(to) + "분 동안 안 맞아 종료");
                        return;
                    }
                    finish(i, (i.step + 1) + "단계 시간 초과 — 보유분은 일반 매도 설정으로");
                    return;
                }
                fire = (i.step + 1) + "단계 시간 초과(" + Engine.g(to) + "분)";
            }
            List<Map<String, Object>> cs = conds(step);
            boolean all = "all".equals(Json.s(step.get("logic")));
            List<String> hit = new ArrayList<>();
            boolean ok = all;
            for (int k = 0; k < cs.size(); k++) {
                Map<String, Object> c = cs.get(k);
                if ("open".equals(Json.s(c.get("t"))) && i.openPx <= 0) needOpen = true;
                boolean r = condOk(i, c, k, pi, isBuy ? "buy" : "sell");
                if (r) hit.add(condText(c));
                if (all) ok = ok && r;
                else ok = ok || r;
            }
            if (fire == null && ok) fire = String.join(" · ", hit);
            i.status = (i.step + 1) + "단계 대기 — " + stepText(step);
            if (fire != null) {
                amount = Json.d(step.get("amount"), 0) > 0 ? Json.d(step.get("amount"), 0) : Json.d(st.get("amount"), 0);
                qtyPct = Json.d(step.get("qty_pct"), 100);
                if (isBuy) {
                    String blk = tr.storyBuyBlock(code);
                    if (blk != null) {
                        i.status = (i.step + 1) + "단계 매수 대기 (" + blk + ")";
                        return;
                    }
                }
                i.pending = true;
                i.pendingAt = now;
            }
        }
        if (needOpen) fetchOpen(i);
        if (fire == null) return;
        String sn = Json.s(st.get("name"));
        String lb = Trader.label(code, i.name);
        String reason = "📖[" + sn + "] " + (i.step + 1) + "단계 " + fire;
        double p = i.lastPx > 0 ? i.lastPx : eng.priceOf(code);
        if (isBuy) {
            if (amount <= 0) amount = tr.cfgNum("buy_amount");
            tr.storyBuy(code, i.name, p, amount, reason);
            synchronized (lock) {
                i.buyPx = p;
                if (i.firstBuyPx <= 0) i.firstBuyPx = p;
                i.high = i.low = p;
                i.buyAt = System.currentTimeMillis();
                i.buys++;
                addLog(i, (i.step + 1) + "단계 매수 " + Engine.won(p) + "원 · " + fire);
                advance(i);
            }
        } else {
            double[] pi = tr.posInfo(code);
            int qty = 0;
            if (pi != null && qtyPct < 100) qty = (int) Math.max(1, Math.floor(pi[0] * qtyPct / 100));
            double pnl = pi != null && pi[1] > 0 && p > 0 ? (p / pi[1] - 1) * 100 : 0;
            Object[] r = tr.sell(code, qty, reason + String.format(Locale.KOREA, " %+.2f%%", pnl), true);
            synchronized (lock) {
                if (!(Boolean) r[0]) {
                    i.pending = false;
                    i.status = (i.step + 1) + "단계 매도 대기 (" + r[1] + ")";
                    return;
                }
                i.sellPx = p;
                i.sells++;
                addLog(i, (i.step + 1) + "단계 매도 " + Engine.won(p) + "원 " + String.format(Locale.KOREA, "%+.2f%%", pnl) + " · " + fire);
                advance(i);
            }
        }
        Logx.add("📖 " + lb + " " + reason);
        save();
    }

    private void fetchOpen(Inst i) {
        try {
            Engine.Rest r = eng.rest();
            if (r == null) return;
            Object[] si = r.stockInfo(i.code);
            double op = si.length > 3 ? (Double) si[3] : 0;
            synchronized (lock) {
                if (op > 0) i.openPx = op;
            }
        } catch (Exception ignored) {
        }
    }

    /** lock 보유 */
    private void advance(Inst i) {
        i.pending = false;
        i.step++;
        i.stepAt = System.currentTimeMillis();
        i.stepPx = i.lastPx;
        i.candleOk.clear();
        Map<String, Object> st = storyOf(i.sid);
        if (st == null || i.step >= steps(st).size()) {
            // 마지막이 매수면 보유분은 일반 자동매도로 넘김
            finish(i, "모든 단계 완료");
        } else {
            i.status = (i.step + 1) + "단계 대기 — " + stepText(steps(st).get(i.step));
        }
    }

    /** lock 보유 */
    private void finish(Inst i, String why) {
        if (i.done) return;
        i.done = true;
        active.remove(i.code);
        i.status = "완료: " + why;
        addLog(i, "완료 — " + why);
        Logx.add("📖 스토리 완료 " + Trader.label(i.code, i.name) + ": " + why);
        kakao.push("📖 스토리 완료\n" + Trader.label(i.code, i.name) + "\n" + why);
    }

    // ───────── 화면용 ─────────
    public Map<String, Object> snapshot() {
        List<Object> ss = new ArrayList<>();
        for (Map<String, Object> s : stories()) {
            List<Object> stx = new ArrayList<>();
            for (Map<String, Object> st : steps(s)) stx.add(stepText(st));
            Map<String, Object> m = new LinkedHashMap<>(s);
            m.put("step_text", stx);
            synchronized (lock) {
                m.put("active", (double) activeCount(Json.s(s.get("id"))));
            }
            ss.add(m);
        }
        List<Object> is = new ArrayList<>();
        synchronized (lock) {
            for (Inst i : inst.values()) {
                Map<String, Object> st = storyOf(i.sid);
                int n = st == null ? 0 : steps(st).size();
                double[] pi = tr.posInfo(i.code);
                double p = i.lastPx > 0 ? i.lastPx : eng.priceOf(i.code);
                is.add(Json.map("code", i.code, "name", i.name, "sid", i.sid, "story", st == null ? "(삭제됨)" : Json.s(st.get("name")),
                        "cond", i.cond, "step", (double) i.step, "steps", (double) n, "status", i.status, "done", i.done,
                        "price", p, "entry", i.entryPx, "buy", i.buyPx, "sell", i.sellPx,
                        "qty", pi == null ? 0.0 : pi[0], "avg", pi == null ? 0.0 : pi[1],
                        "pnl", pi != null && pi[1] > 0 && p > 0 ? (p / pi[1] - 1) * 100 : 0.0,
                        "log", new ArrayList<Object>(i.log), "hoga", tr.hogaNow(i.code)));
            }
        }
        return Json.map("stories", ss, "inst", is);
    }

    public Object[] clearDone() {
        synchronized (lock) {
            inst.values().removeIf(i -> i.done);
        }
        save();
        return new Object[]{true, "완료된 스토리 기록을 지웠습니다"};
    }

    // ───────── 저장 ─────────
    private void save() {
        sync();
        if (file == null) return;
        List<Object> l = new ArrayList<>();
        synchronized (lock) {
            for (Inst i : inst.values())
                l.add(Json.map("sid", i.sid, "code", i.code, "name", i.name, "cond", i.cond, "day", i.day, "step", (double) i.step,
                        "step_at", (double) i.stepAt, "created", (double) i.created, "buy_at", (double) i.buyAt,
                        "entry", i.entryPx, "first", i.firstBuyPx, "buy", i.buyPx, "sell", i.sellPx, "high", i.high, "low", i.low,
                        "open", i.openPx, "step_px", i.stepPx, "done", i.done, "status", i.status, "log", new ArrayList<Object>(i.log),
                        "buys", (double) i.buys, "sells", (double) i.sells));
        }
        try (FileOutputStream o = new FileOutputStream(file)) {
            o.write(Json.stringify(Json.map("inst", l)).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Logx.add("스토리 저장 실패: " + e.getMessage(), "warn");
        }
    }

    private void load() {
        if (file == null || !file.exists()) return;
        try (FileInputStream in = new FileInputStream(file)) {
            Map<String, Object> m = Json.obj(Json.parse(Net.readAll(in)));
            for (Object o : Json.arr(m.get("inst"))) {
                Map<String, Object> x = Json.obj(o);
                Inst i = new Inst();
                i.sid = Json.s(x.get("sid"));
                i.code = Json.s(x.get("code"));
                if (i.code.isEmpty()) continue;
                i.name = Json.s(x.get("name"));
                i.cond = Json.s(x.get("cond"));
                i.day = Json.s(x.get("day"));
                i.step = (int) Json.d(x.get("step"), 0);
                i.stepAt = (long) Json.d(x.get("step_at"), 0);
                i.created = (long) Json.d(x.get("created"), 0);
                i.buyAt = (long) Json.d(x.get("buy_at"), 0);
                i.entryPx = Json.d(x.get("entry"), 0);
                i.firstBuyPx = Json.d(x.get("first"), 0);
                i.buyPx = Json.d(x.get("buy"), 0);
                i.sellPx = Json.d(x.get("sell"), 0);
                i.high = Json.d(x.get("high"), 0);
                i.low = Json.d(x.get("low"), 0);
                i.openPx = Json.d(x.get("open"), 0);
                i.stepPx = Json.d(x.get("step_px"), 0);
                i.done = Json.b(x.get("done"));
                i.status = Json.s(x.get("status"));
                i.buys = (int) Json.d(x.get("buys"), 0);
                i.sells = (int) Json.d(x.get("sells"), 0);
                for (Object lo : Json.arr(x.get("log"))) i.log.add(Json.s(lo));
                inst.put(i.code, i);
            }
        } catch (Exception e) {
            Logx.add("스토리 기록 읽기 실패: " + e.getMessage(), "warn");
        }
    }
}
