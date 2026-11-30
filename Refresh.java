/*
  MC 时长 · 一次性静态分析刷新（Java 版）
  ---------------------------------------
  作用：扫存档统计 + 会话日志 → 更新 PCL 主页卡片 + 面板页 + 会话索引，然后退出。
  没有常驻进程、不开端口、不联网。

  用法：  javaw -jar refresh.jar        （静默，主页【更新统计】按钮走的就是这个）
          java  -jar refresh.jar        （有控制台，能看日志）
  编译：  javac -encoding UTF-8 --release 11 -d . Refresh.java
          jar --create --file refresh.jar --main-class Refresh Refresh.class
*/

import java.io.*;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.*;
import java.util.stream.*;
import java.util.zip.GZIPInputStream;

public class Refresh {

    static final Charset UTF8 = StandardCharsets.UTF_8;
    static final long DAY = 86400L;
    static final long MC_DAY = 1200L;   // 1 游戏日 = 20 分钟现实时间
    static final String[] STAT_KEYS = {
            "minecraft:play_time", "play_one_minute", "minecraft:total_world_time"
    };
    static final String X0 = "<!-- ===== 统计卡片 开始（自动生成，改这里会被覆盖） ===== -->";
    static final String X1 = "<!-- ===== 统计卡片 结束 ===== -->";

    static Path DIR, HOME, INDEX, PANEL, TPL, XAML_TPL, PCL_CUSTOM, PCL_DIR;
    static Path CLI_PCL_DIR;   // --pcl 传入的 PCL 数据目录
    static Path CLI_MC_DIR;    // --mc  传入的游戏根目录（.minecraft），不依赖 PCL
    static PrintStream out;

    // ================= 入口 =================
    public static void main(String[] args) {
        // 控制台用系统原生编码输出，避免中文乱码；静默运行时无所谓
        try {
            String enc = System.getProperty("native.encoding", "GBK");
            out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, enc);
        } catch (Exception e) {
            out = System.out;
        }
        long t0 = System.currentTimeMillis();
        try {
            DIR = Paths.get(System.getProperty("user.dir"));
            // 若从别处启动，以 jar / class 所在目录为准
            try {
                Path jar = Paths.get(Refresh.class.getProtectionDomain().getCodeSource().getLocation().toURI());
                Path d = Files.isDirectory(jar) ? jar : jar.getParent();
                if (d != null && Files.exists(d.resolve("panel.tpl.html"))) DIR = d;
            } catch (Exception ignore) { }

            HOME = DIR.resolve("PCL主页.xaml");
            INDEX = DIR.resolve("sessions.json");
            PANEL = DIR.resolve("panel.html");
            TPL = DIR.resolve("panel.tpl.html");
            XAML_TPL = DIR.resolve("PCL主页.tpl.xaml");

            // 刚克隆下来时只有模板，没有 PCL主页.xaml —— 从模板生成一份
            try {
                if (!Files.exists(HOME) && Files.exists(XAML_TPL)) {
                    Files.copy(XAML_TPL, HOME);
                    log("主页：从模板 PCL主页.tpl.xaml 生成首份 PCL主页.xaml");
                }
            } catch (Exception ignore) { }

            // 可选参数：--pcl "<PCL 数据目录>"、--mc "<游戏根目录>"（安装器或 refresh.vbs 传进来）
            for (int i = 0; i < args.length; i++) {
                if ("--pcl".equals(args[i]) && i + 1 < args.length) {
                    try { CLI_PCL_DIR = Paths.get(args[++i]); } catch (Exception ignore) { }
                } else if ("--mc".equals(args[i]) && i + 1 < args.length) {
                    try { CLI_MC_DIR = Paths.get(args[++i]); } catch (Exception ignore) { }
                }
            }

            // 找不到 PCL 也能跑：只更新面板，不碰主页（没有 PCL 的人照样能看统计）
            PCL_CUSTOM = pclCustomPath();
            if (PCL_CUSTOM == null) {
                log("· 没找到 PCL 的主页文件，本次只生成面板，不动主页");
            } else {
                PCL_DIR = PCL_CUSTOM.getParent();
            }

            run(t0);
        } catch (Exception e) {
            log("✗ 运行出错：" + e);
            e.printStackTrace(out);
            System.exit(1);
        }
    }

    static void log(String s) { out.println(s); }

    // ================= 定位 PCL / Minecraft 根目录 =================
    static Path pclCustomPath() {
        // 0) 命令行指定（安装器或 refresh.vbs 传进来的）。校验不过就静默忽略
        if (CLI_PCL_DIR != null) {
            try {
                if (Files.isDirectory(CLI_PCL_DIR) && Files.exists(CLI_PCL_DIR.resolve("Setup.ini"))) {
                    log("PCL 目录：" + CLI_PCL_DIR + "（命令行指定）");
                    return CLI_PCL_DIR.resolve("Custom.xaml");
                }
            } catch (Exception ignore) { }
        }

        // 1) 安装器写下的 config.ini（唯一缓存，不再有 pcl-path.txt）
        String cfg = configValue("pcl");
        if (cfg != null) {
            try {
                Path dir = Paths.get(cfg);
                if (Files.isDirectory(dir) && Files.exists(dir.resolve("Setup.ini"))) {
                    log("PCL 目录：" + dir + "（安装时记录）");
                    return dir.resolve("Custom.xaml");
                }
            } catch (Exception ignore) { }
        }

        // 2) 在脚本上一级 / 上两级 / 上三级目录里扫，找带 Setup.ini 的 PCL 文件夹
        Path fallback = null;
        List<Path> bases = new ArrayList<>();
        if (DIR.getParent() != null) bases.add(DIR.getParent());
        if (DIR.getParent() != null && DIR.getParent().getParent() != null) bases.add(DIR.getParent().getParent());
        if (DIR.getParent() != null && DIR.getParent().getParent() != null
                && DIR.getParent().getParent().getParent() != null) bases.add(DIR.getParent().getParent().getParent());

        Path found = null;
        outer:
        for (Path base : bases) {
            for (Path d : listDirs(base)) {
                if (!Files.exists(d.resolve("Setup.ini"))) continue;
                boolean hasExe = false;
                try (Stream<Path> f = Files.list(d)) {
                    hasExe = f.anyMatch(p -> {
                        String n = p.getFileName().toString();
                        return n.matches("(?i)^Plain Craft Launcher.*\\.exe$");
                    });
                } catch (Exception ignore) { }
                if (hasExe) { found = d; break outer; }   // 程序目录（Setup.ini 同放）
                if (fallback == null) fallback = d;        // PCL 数据目录
            }
        }
        Path chosen = found != null ? found : fallback;
        if (chosen != null) {
            log("PCL 目录：" + chosen + "（就近扫到）");
            return chosen.resolve("Custom.xaml");
        }

        // 3) 常见位置
        String home = System.getenv("USERPROFILE");
        if (home == null) home = System.getProperty("user.home");
        for (String rel : new String[]{"Desktop\\PCL", "Desktop\\PCL2", "AppData\\Roaming\\PCL"}) {
            Path dir = Paths.get(home, rel);
            if (Files.isDirectory(dir) && Files.exists(dir.resolve("Setup.ini"))) {
                log("PCL 目录：" + dir + "（常见位置）");
                return dir.resolve("Custom.xaml");
            }
        }
        // 找不到就认了，不瞎猜一个不存在的路径
        return null;
    }

    static Path mcRoot() {
        // 0) 命令行 --mc（安装器传的），其次是 config.ini 里的 game。
        //    这两条都不依赖 PCL —— 没有 PCL、或 PCL 装在别处都能用。
        if (CLI_MC_DIR != null && Files.isDirectory(CLI_MC_DIR.resolve("versions"))) return CLI_MC_DIR;
        String cfgGame = configValue("game");
        if (cfgGame != null) {
            try {
                Path g = Paths.get(cfgGame);
                if (Files.isDirectory(g.resolve("versions"))) {
                    log("游戏目录：" + g + "（安装时记录）");
                    return g;
                }
            } catch (Exception ignore) { }
        }

        // 1) Setup.ini 里的 LaunchFolderSelect
        if (PCL_DIR == null) return null;
        try {
            Path ini = PCL_DIR.resolve("Setup.ini");
            String txt = readText(ini);
            Matcher m = Pattern.compile("(?m)^\\s*LaunchFolderSelect\\s*[:=]\\s*\"?([^\\r\\n\"]+)\"?").matcher(txt);
            if (m.find()) {
                String p = m.group(1).trim().replaceAll("\\\\+$", "");
                if (!p.isEmpty()) {
                    Path cand;
                    if (p.charAt(0) == '$') {
                        // PCL 的 "$.minecraft" 相对写法，相对于 PCL 数据目录的上一层
                        Path base = PCL_DIR.getParent();
                        cand = base.resolve(p.substring(1).replaceFirst("^[\\\\/]+", ""));
                    } else {
                        cand = Paths.get(p);
                    }
                    if (Files.exists(cand)) return cand;
                }
            }
        } catch (Exception ignore) { }

        // 2) 兜底：PCL 数据目录旁边的 .minecraft
        try {
            Path g = PCL_DIR.getParent().resolve(".minecraft");
            if (Files.isDirectory(g)) return g;
        } catch (Exception ignore) { }
        return null;
    }

    // ================= 小工具 =================
    static String pad(long n) { return (n < 10 ? "0" : "") + n; }

    static String dayKey(long ms) {
        return Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate().toString();
    }

    static String dayKey(LocalDate d) { return d.toString(); }

    static String fmtDur(double raw) {
        long sec = Math.max(0, Math.round(raw));
        long h = sec / 3600, m = (sec % 3600) / 60, s = sec % 60;
        if (h > 0) return h + " 小时 " + (m > 0 ? m + " 分" : "");
        if (m > 0) return m + " 分 " + (s > 0 ? s + " 秒" : "");
        return s + " 秒";
    }

    static String fmtShort(double raw) {
        long sec = Math.max(0, Math.round(raw));
        long h = sec / 3600;
        long m = Math.round((sec % 3600) / 60.0);
        if (h > 0) return h + "h" + (m > 0 ? m + "m" : "");
        return m + "m";
    }

    static String esc(String s) {
        return String.valueOf(s)
                .replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("\"", "&quot;");
    }

    static List<Path> listDirs(Path base) {
        if (base == null || !Files.isDirectory(base)) return new ArrayList<>();
        try (Stream<Path> s = Files.list(base)) {
            return s.filter(Files::isDirectory)
                    .filter(p -> !p.getFileName().toString().startsWith("."))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .collect(Collectors.toList());
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    /** 读 UTF-8 文本（自动吃掉 BOM）；读不了返回 null。故意不用 Files.readString，兼容 Java 8。 */
    static String readText(Path p) {
        try {
            byte[] b = Files.readAllBytes(p);
            int off = (b.length >= 3 && (b[0] & 0xFF) == 0xEF && (b[1] & 0xFF) == 0xBB && (b[2] & 0xFF) == 0xBF) ? 3 : 0;
            return new String(b, off, b.length - off, UTF8);
        } catch (Exception e) {
            return null;
        }
    }

    /** 写 UTF-8 文本（不用 Files.writeString，兼容 Java 8）。 */
    static void writeText(Path p, String s) throws IOException {
        Files.write(p, s.getBytes(UTF8));
    }

    /** 读安装器写的 config.ini 里的 key=value；没有该键返回 null。 */
    static String configValue(String key) {
        Path cfg = DIR.resolve("config.ini");
        if (!Files.isRegularFile(cfg)) return null;
        String txt = readText(cfg);
        if (txt == null) return null;
        for (String line : txt.split("\\r?\\n")) {
            int i = line.indexOf('=');
            if (i <= 0) continue;
            if (line.substring(0, i).trim().equalsIgnoreCase(key)) {
                String v = line.substring(i + 1).trim();
                return v.isEmpty() ? null : v;
            }
        }
        return null;
    }

    // ================= 会话日志解析 =================
    // 一行形如：[2811月2026 15:38:57.987] [main/INFO] ...（日期部分随区域设置变化，只取时间）
    static final Pattern TS = Pattern.compile("\\[[^\\]\\n]{0,24}?(\\d{2}):(\\d{2}):(\\d{2})[.,]\\d{3}\\]");

    /** 返回 {first, last}，单位秒；没有时间戳则返回 null */
    static int[] parseTimes(String text) {
        Matcher m = TS.matcher(text);
        Integer first = null, last = null;
        while (m.find()) {
            int v = Integer.parseInt(m.group(1)) * 3600
                    + Integer.parseInt(m.group(2)) * 60
                    + Integer.parseInt(m.group(3));
            if (first == null) first = v;
            last = v;
        }
        if (first == null) return null;
        return new int[]{first, last};
    }

    static int sessionSec(Integer first, Integer last) {
        if (first == null || last == null) return 0;
        long d = (long) last - first;
        if (d < 0) d += DAY;      // 跨零点
        if (d > DAY) d = DAY;     // 异常值保护
        return (int) d;
    }

    // ================= 索引 =================
    static class Sess {
        String i, f, d;
        Integer s, e;
        int sec;
        boolean live;
    }

    static List<Sess> loadIndex() {
        List<Sess> list = new ArrayList<>();
        String txt = readText(INDEX);
        if (txt == null) return list;
        try {
            Object root = Json.parse(txt);
            if (root instanceof Map) {
                Object arr = ((Map<?, ?>) root).get("sessions");
                if (arr instanceof List) {
                    for (Object o : (List<?>) arr) {
                        if (!(o instanceof Map)) continue;
                        Map<?, ?> m = (Map<?, ?>) o;
                        Sess s = new Sess();
                        s.i = str(m.get("i"));
                        s.f = str(m.get("f"));
                        s.d = str(m.get("d"));
                        s.s = m.get("s") == null ? null : (int) Math.round(num(m.get("s")));
                        s.e = m.get("e") == null ? null : (int) Math.round(num(m.get("e")));
                        s.sec = (int) Math.round(num(m.get("sec")));
                        s.live = num(m.get("live")) > 0;
                        if (s.i != null && s.f != null && s.d != null) list.add(s);
                    }
                }
            }
        } catch (Exception e) {
            log("⚠ 索引读取失败，按空索引处理：" + e.getMessage());
        }
        return list;
    }

    static String str(Object o) { return o == null ? null : String.valueOf(o); }

    static double num(Object o) {
        if (o instanceof Number) return ((Number) o).doubleValue();
        if (o == null) return 0;
        try { return Double.parseDouble(String.valueOf(o)); } catch (Exception e) { return 0; }
    }

    static void saveIndex(List<Sess> sessions) {
        StringBuilder b = new StringBuilder();
        b.append("{\"version\":1,\"sessions\":[");
        for (int k = 0; k < sessions.size(); k++) {
            Sess s = sessions.get(k);
            if (k > 0) b.append(',');
            b.append("{\"i\":").append(jstr(s.i))
                    .append(",\"f\":").append(jstr(s.f))
                    .append(",\"d\":").append(jstr(s.d))
                    .append(",\"s\":").append(s.s == null ? "null" : s.s)
                    .append(",\"e\":").append(s.e == null ? "null" : s.e)
                    .append(",\"sec\":").append(s.sec);
            if (s.live) b.append(",\"live\":1");
            b.append('}');
        }
        b.append("],\"updated\":").append(jstr(Instant.now().toString())).append('}');
        try {
            writeText(INDEX, b.toString());
        } catch (Exception e) {
            log("⚠ 索引写入失败：" + e.getMessage());
        }
    }

    static String jstr(String s) {
        if (s == null) return "null";
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.append('"').toString();
    }

    // ================= 扫描 =================
    static class Save { String name; int sec; String last = ""; }
    static class InstStat { String name; List<Save> saves = new ArrayList<>(); }

    static int worldTicks(Path worldDir) {
        Path stats = worldDir.resolve("stats");
        if (!Files.isDirectory(stats)) return 0;
        int ticks = 0;
        List<Path> files;
        try (Stream<Path> s = Files.list(stats)) {
            files = s.filter(p -> p.getFileName().toString().toLowerCase().endsWith(".json"))
                    .collect(Collectors.toList());
        } catch (Exception e) {
            return 0;
        }
        for (Path f : files) {
            String txt = readText(f);
            if (txt == null) continue;
            for (String key : STAT_KEYS) {
                Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(\\d+)").matcher(txt);
                if (m.find()) {
                    long n;
                    try { n = Long.parseLong(m.group(1)); } catch (Exception e) { continue; }
                    if (n > 0) {
                        if (n > ticks) ticks = (int) Math.min(Integer.MAX_VALUE, n);
                        break;
                    }
                }
            }
        }
        return ticks;
    }

    static List<Save> savesOf(Path instDir) {
        List<Save> res = new ArrayList<>();
        Path saves = instDir.resolve("saves");
        if (!Files.isDirectory(saves)) return res;
        for (Path d : listDirs(saves)) {
            Save w = new Save();
            w.name = d.getFileName().toString();
            w.sec = (int) Math.floor(worldTicks(d) / 20.0);
            try {
                long mt = Files.getLastModifiedTime(d.resolve("level.dat")).toMillis();
                w.last = dayKey(mt);
            } catch (Exception ignore) { }
            res.add(w);
        }
        return res;
    }

    // ================= 汇总结构 =================
    static class InstRow { String name; double sec, stat; String last = ""; }
    static class SaveRow { String inst, name, last = ""; double sec; }

    static class Stat {
        double totalSess, totalStat, week7, week30, today, yesterday;
        int dayCount, sessions;
        String firstDay = "", lastDay = "";
        List<InstRow> instRows = new ArrayList<>();
        List<SaveRow> saveRows = new ArrayList<>();
        Map<String, Long> dayTotals = new HashMap<>();
        Map<String, Map<String, Long>> dayInst = new HashMap<>();
        LocalDateTime updated = LocalDateTime.now();
    }

    // ================= 主流程 =================
    static void run(long t0) throws Exception {
        Path root = mcRoot();
        if (root == null) {
            log("✗ 找不到 Minecraft 根目录（PCL 的 Setup.ini 里没读到）");
            System.exit(1);
            return;
        }
        log("MC 根目录：" + root);

        List<Sess> idx = loadIndex();
        Set<String> known = new HashSet<>();
        for (Sess s : idx) known.add(s.i + "|" + s.f);

        List<Sess> liveSessions = new ArrayList<>();
        int added = 0;

        List<Path> instances = listDirs(root.resolve("versions"));
        List<InstStat> instStats = new ArrayList<>();

        for (Path inst : instances) {
            String instName = inst.getFileName().toString();
            Path logDir = inst.resolve("logs");

            // 1) 会话日志（.log.gz，解析首尾时间戳）
            if (Files.isDirectory(logDir)) {
                List<Path> files;
                try (Stream<Path> s = Files.list(logDir)) {
                    files = s.filter(p -> p.getFileName().toString().matches("\\d{4}-\\d{2}-\\d{2}-\\d+\\.log\\.gz"))
                            .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                            .collect(Collectors.toList());
                } catch (Exception e) {
                    files = new ArrayList<>();
                }
                for (Path f : files) {
                    String n = f.getFileName().toString();
                    String key = instName + "|" + n;
                    if (known.contains(key)) continue;
                    String txt;
                    try (GZIPInputStream gz = new GZIPInputStream(Files.newInputStream(f))) {
                        txt = new String(readAll(gz), UTF8);
                    } catch (Exception e) {
                        continue;
                    }
                    int[] t = parseTimes(txt);
                    Sess s = new Sess();
                    s.i = instName;
                    s.f = n;
                    s.d = n.substring(0, 10);
                    s.s = t == null ? null : t[0];
                    s.e = t == null ? null : t[1];
                    s.sec = sessionSec(s.s, s.e);
                    idx.add(s);
                    known.add(key);
                    added++;
                }
            }

            // 2) 存档统计（累计，每次重读）
            InstStat st = new InstStat();
            st.name = instName;
            st.saves = savesOf(inst);
            instStats.add(st);

            // 3) latest.log：还在进行 / 最近一次还没归档的会话（现算，不进索引）
            try {
                Path lp = logDir.resolve("latest.log");
                if (Files.exists(lp)) {
                    String txt = readText(lp);
                    int[] t = parseTimes(txt);
                    int sec = sessionSec(t == null ? null : t[0], t == null ? null : t[1]);
                    if (sec > 0) {
                        Sess s = new Sess();
                        s.i = instName;
                        s.d = dayKey(Files.getLastModifiedTime(lp).toMillis());
                        s.s = t[0];
                        s.e = t[1];
                        s.sec = sec;
                        s.live = true;
                        liveSessions.add(s);
                    }
                }
            } catch (Exception ignore) { }
        }

        // 排序：日期 + 小时
        idx.sort(Comparator.comparing((Sess s) -> s.d + pad((s.s == null ? 0 : s.s) / 3600)));
        saveIndex(idx);
        log("会话索引：共 " + idx.size() + " 条（本次新增 " + added + " 条）");

        // ---------- 汇总 ----------
        // latest.log 的会话若已归档成 .gz（同实例、起始时间相近）就跳过，避免重复计数
        List<Sess> allSessions = new ArrayList<>(idx);
        for (Sess l : liveSessions) {
            boolean dup = false;
            for (Sess s : idx) {
                if (Objects.equals(s.i, l.i) && Math.abs((s.s == null ? 0 : s.s) - (l.s == null ? 0 : l.s)) < 120) {
                    dup = true;
                    break;
                }
            }
            if (!dup) allSessions.add(l);
        }

        Stat st = new Stat();
        Map<String, Long> dayTotals = new HashMap<>();
        Map<String, Map<String, Long>> dayInst = new HashMap<>();
        Map<String, Long> instSess = new HashMap<>();
        Map<String, String> instLast = new HashMap<>();

        for (Sess s : allSessions) {
            long sec = Math.max(0, s.sec);
            dayTotals.merge(s.d, sec, Long::sum);
            dayInst.computeIfAbsent(s.d, k -> new HashMap<>()).merge(s.i, sec, Long::sum);
            instSess.merge(s.i, sec, Long::sum);
            String prev = instLast.get(s.i);
            if (prev == null || s.d.compareTo(prev) > 0) instLast.put(s.i, s.d);
            st.totalSess += sec;
        }
        st.dayTotals = dayTotals;
        st.dayInst = dayInst;
        st.sessions = allSessions.size();

        List<String> days = new ArrayList<>(dayTotals.keySet());
        Collections.sort(days);
        st.dayCount = days.size();
        st.firstDay = days.isEmpty() ? "" : days.get(0);
        st.lastDay = days.isEmpty() ? "" : days.get(days.size() - 1);

        LocalDate now = LocalDate.now();
        st.today = dayTotals.getOrDefault(dayKey(now), 0L);
        st.yesterday = dayTotals.getOrDefault(dayKey(now.minusDays(1)), 0L);
        for (int i = 0; i < 7; i++) st.week7 += dayTotals.getOrDefault(dayKey(now.minusDays(i)), 0L);
        for (int i = 0; i < 30; i++) st.week30 += dayTotals.getOrDefault(dayKey(now.minusDays(i)), 0L);

        // 存档榜
        for (InstStat is : instStats) {
            for (Save w : is.saves) {
                if (w.sec > 0) {
                    SaveRow r = new SaveRow();
                    r.inst = is.name;
                    r.name = w.name;
                    r.sec = w.sec;
                    r.last = w.last;
                    st.saveRows.add(r);
                }
                st.totalStat += w.sec;
            }
        }
        st.saveRows.sort((a, b) -> Double.compare(b.sec, a.sec));

        // 实例榜：会话口径为主，存档统计作对照
        for (Map.Entry<String, Long> e : instSess.entrySet()) {
            InstRow r = new InstRow();
            r.name = e.getKey();
            r.sec = e.getValue();
            r.last = instLast.getOrDefault(e.getKey(), "");
            st.instRows.add(r);
        }
        for (InstStat is : instStats) {
            double sum = 0;
            for (Save w : is.saves) sum += w.sec;
            InstRow row = null;
            for (InstRow r : st.instRows) if (r.name.equals(is.name)) { row = r; break; }
            if (row != null) row.stat = sum;
            else if (sum > 0) {
                InstRow r = new InstRow();
                r.name = is.name;
                r.sec = 0;
                r.stat = sum;
                st.instRows.add(r);
            }
        }
        for (InstRow r : st.instRows) if (r.stat < 0) r.stat = 0;
        st.instRows.sort((a, b) -> Double.compare(Math.max(b.sec, b.stat), Math.max(a.sec, a.stat)));

        writeHomepage(st);
        writePanel(st);
        log("主页：" + HOME + (PCL_CUSTOM == null ? "（未接入 PCL）" : "（已同步到 " + PCL_CUSTOM + "）"));
        log("面板：" + PANEL);
        log(String.format(Locale.ROOT, "用时 %.1f 秒", (System.currentTimeMillis() - t0) / 1000.0));
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return bo.toByteArray();
    }

    // ================= 主页 XAML =================
    static String row(String label, String right, boolean dim, boolean strong) {
        String col = dim ? " Foreground=\"{DynamicResource ColorBrush4}\""
                : (strong ? " Foreground=\"{DynamicResource ColorBrush1}\" FontWeight=\"Bold\"" : "");
        return "            <Grid Margin=\"0,3,0,3\">\n"
                + "                <Grid.ColumnDefinitions><ColumnDefinition Width=\"*\" /><ColumnDefinition Width=\"Auto\" /></Grid.ColumnDefinitions>\n"
                + "                <TextBlock FontSize=\"13\"" + col + " TextTrimming=\"CharacterEllipsis\" Text=\"" + esc(label) + "\" />\n"
                + "                <TextBlock Grid.Column=\"1\" FontSize=\"13\" Margin=\"12,0,0,0\"" + col + " Text=\"" + esc(right) + "\" />\n"
                + "            </Grid>";
    }

    static String row(String label, String right) { return row(label, right, false, false); }

    static String bar(long sec, long max) {
        int n = max > 0 ? (int) Math.max(0, Math.round(sec * 12.0 / max)) : 0;
        if (n <= 0) return "·";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) b.append('▇');
        return b.toString();
    }

    static String buildCard(Stat st) {
        String[] wd = {"周日", "周一", "周二", "周三", "周四", "周五", "周六"};
        String todayName = wd[LocalDate.now().getDayOfWeek().getValue() % 7];
        List<String> L = new ArrayList<>();
        L.add("<local:MyCard Grid.Column=\"0\" Grid.Row=\"0\" Title=\"游戏时长\" Margin=\"0,0,8,0\">");
        L.add("    <StackPanel Margin=\"25,40,23,15\">");
        L.add("        <TextBlock FontSize=\"24\" FontWeight=\"Bold\" HorizontalAlignment=\"Center\" Foreground=\"{DynamicResource ColorBrush1}\" Text=\"" + esc(fmtDur(st.totalSess)) + "\" />");
        L.add("        <TextBlock FontSize=\"11\" HorizontalAlignment=\"Center\" Margin=\"0,4,0,0\" Foreground=\"{DynamicResource ColorBrush4}\" Text=\""
                + esc("共 " + st.sessions + " 次启动 · 折合 " + (long) Math.floor(st.totalSess / MC_DAY) + " 个游戏日") + "\" />");
        L.add("        <StackPanel Margin=\"6,10,6,0\">");
        L.add(row("今天（" + todayName + "）", fmtDur(st.today)));
        L.add(row("昨天", fmtDur(st.yesterday)));
        L.add(row("近 7 天", fmtDur(st.week7)));
        L.add(row("近 30 天", fmtDur(st.week30)));
        L.add("        </StackPanel>");
        L.add("        <TextBlock FontSize=\"11\" Foreground=\"{DynamicResource ColorBrush4}\" HorizontalAlignment=\"Center\" Margin=\"0,10,0,0\" TextWrapping=\"Wrap\" Text=\""
                + esc("更新于 " + pad(st.updated.getHour()) + ":" + pad(st.updated.getMinute()) + " · 点下面按钮重算") + "\" />");
        L.add("        <local:MyButton Margin=\"0,10,0,0\" Height=\"34\" HorizontalAlignment=\"Center\" Padding=\"18,0,18,0\" Text=\"更新统计\" EventType=\"打开文件\" EventData=\"wscript.exe|"
                + esc(DIR.resolve("refresh.vbs").toString()) + "\" ToolTip=\"扫描存档与会话日志，重算全部数字（静默，约 1 秒）\" />");
        L.add("        <local:MyButton Margin=\"0,8,0,0\" Height=\"34\" HorizontalAlignment=\"Center\" Padding=\"18,0,18,0\" Text=\"刷新主页\" EventType=\"刷新主页\" EventData=\"\" ToolTip=\"统计算完后点这个，让 PCL 重新读取数字\" />");
        L.add("        <local:MyButton Margin=\"0,8,0,0\" Height=\"34\" HorizontalAlignment=\"Center\" Padding=\"18,0,18,0\" Text=\"打开完整面板\" EventType=\"打开文件\" EventData=\""
                + esc(PANEL.toString()) + "\" ToolTip=\"打开日历热力图 / 每实例 / 每存档明细（本地网页）\" />");
        L.add("    </StackPanel>");
        L.add("</local:MyCard>");
        return String.join("\n", L);
    }

    static String buildRight(Stat st) {
        List<String> L = new ArrayList<>();
        L.add("<local:MyCard Grid.Column=\"1\" Grid.Row=\"0\" Title=\"最近 14 天\" Margin=\"8,0,0,0\">");
        L.add("    <StackPanel Margin=\"25,40,23,15\">");
        LocalDate now = LocalDate.now();
        List<String> keys = new ArrayList<>();
        long max = 1;
        for (int i = 0; i < 14; i++) {
            String k = dayKey(now.minusDays(i));
            keys.add(k);
            max = Math.max(max, st.dayTotals.getOrDefault(k, 0L));
        }
        for (String k : keys) {
            long sec = st.dayTotals.getOrDefault(k, 0L);
            L.add("        <Grid Margin=\"0,2,0,2\">");
            L.add("            <Grid.ColumnDefinitions><ColumnDefinition Width=\"Auto\" /><ColumnDefinition Width=\"*\" /><ColumnDefinition Width=\"Auto\" /></Grid.ColumnDefinitions>");
            L.add("            <TextBlock FontSize=\"12\" Foreground=\"{DynamicResource ColorBrush4}\" Width=\"48\" Text=\"" + esc(k.substring(5)) + "\" />");
            L.add("            <TextBlock Grid.Column=\"1\" FontSize=\"11\" Margin=\"6,0,6,0\" Foreground=\"{DynamicResource ColorBrush3}\" Text=\"" + esc(bar(sec, max)) + "\" />");
            L.add("            <TextBlock Grid.Column=\"2\" FontSize=\"12\" Text=\"" + esc(sec != 0 ? fmtShort(sec) : "—") + "\" />");
            L.add("        </Grid>");
        }
        L.add("    </StackPanel>");
        L.add("</local:MyCard>");
        return String.join("\n", L);
    }

    static String buildInstCard(Stat st) {
        List<String> L = new ArrayList<>();
        L.add("<local:MyCard Title=\"各整合包\" Margin=\"0,0,0,15\">");
        L.add("    <StackPanel Margin=\"25,40,23,15\">");
        if (st.instRows.isEmpty()) L.add("        <TextBlock FontSize=\"13\" Foreground=\"{DynamicResource ColorBrush4}\" Text=\"还没有记录\" />");
        int n = Math.min(8, st.instRows.size());
        for (int i = 0; i < n; i++) {
            InstRow r = st.instRows.get(i);
            double sec = Math.max(r.sec, r.stat);
            L.add(row(r.name, fmtDur(sec) + (r.last.isEmpty() ? "" : "  ·  最近 " + r.last.substring(5))));
        }
        if (st.instRows.size() > 8) L.add(row("……另有 " + (st.instRows.size() - 8) + " 个实例", "", true, false));
        L.add("    </StackPanel>");
        L.add("</local:MyCard>");
        return String.join("\n", L);
    }

    static String buildSaveCard(Stat st) {
        List<String> L = new ArrayList<>();
        L.add("<local:MyCard Title=\"各存档\" Margin=\"0,0,0,0\">");
        L.add("    <StackPanel Margin=\"25,40,23,15\">");
        if (st.saveRows.isEmpty()) L.add("        <TextBlock FontSize=\"13\" Foreground=\"{DynamicResource ColorBrush4}\" Text=\"没读到存档统计\" />");
        int n = Math.min(8, st.saveRows.size());
        for (int i = 0; i < n; i++) {
            SaveRow r = st.saveRows.get(i);
            L.add(row(r.name, fmtDur(r.sec) + "  ·  " + r.inst));
        }
        if (st.saveRows.size() > 8) L.add(row("……另有 " + (st.saveRows.size() - 8) + " 个存档", "", true, false));
        L.add("    </StackPanel>");
        L.add("</local:MyCard>");
        return String.join("\n", L);
    }

    static void writeHomepage(Stat st) {
        String t = readText(HOME);
        if (t == null) t = "";
        int a = t.indexOf(X0), b = t.indexOf(X1);
        if (a < 0 || b < 0 || b < a) {
            log("✗ 主页模板里找不到统计卡片标记，跳过写入");
            return;
        }
        String block = X0 + "\n"
                + "<Grid Margin=\"0,0,0,15\">\n"
                + "    <Grid.ColumnDefinitions><ColumnDefinition Width=\"*\" /><ColumnDefinition Width=\"*\" /></Grid.ColumnDefinitions>\n"
                + "    <Grid.RowDefinitions><RowDefinition Height=\"Auto\" /></Grid.RowDefinitions>\n"
                + buildCard(st) + "\n\n" + buildRight(st) + "\n"
                + "</Grid>\n"
                + buildInstCard(st) + "\n" + buildSaveCard(st) + "\n" + X1;
        String outText = t.substring(0, a) + block + t.substring(b + X1.length());
        try {
            writeText(HOME, outText);
        } catch (Exception e) {
            log("⚠ 主页写入失败：" + e.getMessage());
            return;
        }
        if (PCL_CUSTOM == null) {
            log("· 没有 PCL，主页只写在本目录，未同步");
            return;
        }
        try {
            Path tmp = Paths.get(PCL_CUSTOM.toString() + ".tmp");
            Files.createDirectories(PCL_CUSTOM.getParent());
            writeText(tmp, outText);
            try {
                Files.move(tmp, PCL_CUSTOM, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception e) {
                Files.move(tmp, PCL_CUSTOM, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            log("⚠ 镜像写入失败：" + e.getMessage());
        }
    }

    // ================= 面板 HTML =================
    static void writePanel(Stat st) {
        String tpl = readText(TPL);
        if (tpl == null) {
            log("⚠ 找不到 panel.tpl.html，跳过面板生成");
            return;
        }
        List<String> days = new ArrayList<>(st.dayTotals.keySet());
        Collections.sort(days);
        long maxDay = 1;
        for (String d : days) maxDay = Math.max(maxDay, st.dayTotals.get(d));

        // 最近 90 天热力
        LocalDate now = LocalDate.now();
        List<String[]> cells = new ArrayList<>();
        for (int i = 89; i >= 0; i--) {
            String k = dayKey(now.minusDays(i));
            long v = st.dayTotals.getOrDefault(k, 0L);
            cells.add(new String[]{k, String.valueOf(v)});
        }
        StringBuilder heat = new StringBuilder();
        for (int i = 0; i < cells.size(); i += 7) {
            heat.append("<div class=\"wk\">");
            for (int j = i; j < Math.min(i + 7, cells.size()); j++) {
                String k = cells.get(j)[0];
                long v = Long.parseLong(cells.get(j)[1]);
                int lvl = v == 0 ? 0 : (v < 1800 ? 1 : (v < 5400 ? 2 : (v < 10800 ? 3 : 4)));
                heat.append("<i class=\"cell l").append(lvl).append("\" title=\"")
                        .append(k).append(" · ").append(v > 0 ? fmtDur(v) : "没玩").append("\"></i>");
            }
            heat.append("</div>");
        }

        // 实例表
        StringBuilder instHtml = new StringBuilder();
        for (InstRow r : st.instRows) {
            instHtml.append("<tr><td>").append(esc(r.name)).append("</td><td class=\"num\">")
                    .append(fmtDur(Math.max(r.sec, r.stat))).append("</td><td class=\"num dim\">")
                    .append(r.last.isEmpty() ? "—" : esc(r.last)).append("</td></tr>");
        }

        // 存档表
        StringBuilder saveHtml = new StringBuilder();
        for (SaveRow r : st.saveRows) {
            saveHtml.append("<tr><td>").append(esc(r.name)).append("</td><td class=\"dim\">")
                    .append(esc(r.inst)).append("</td><td class=\"num\">").append(fmtDur(r.sec))
                    .append("</td><td class=\"num dim\">").append(r.last.isEmpty() ? "—" : esc(r.last))
                    .append("</td></tr>");
        }

        // 最近 60 天明细
        StringBuilder dayHtml = new StringBuilder();
        List<String> rev = new ArrayList<>(days);
        Collections.reverse(rev);
        for (int i = 0; i < Math.min(60, rev.size()); i++) {
            String d = rev.get(i);
            long v = st.dayTotals.getOrDefault(d, 0L);
            int pct = (int) Math.round(v * 100.0 / maxDay);
            Map<String, Long> per = st.dayInst.getOrDefault(d, new HashMap<>());
            List<Map.Entry<String, Long>> es = new ArrayList<>(per.entrySet());
            es.sort((x, y) -> Long.compare(y.getValue(), x.getValue()));
            StringBuilder insts = new StringBuilder();
            for (Map.Entry<String, Long> e : es) {
                if (insts.length() > 0) insts.append(" · ");
                insts.append(e.getKey()).append(' ').append(fmtShort(e.getValue()));
            }
            dayHtml.append("<div class=\"dayrow\"><span class=\"d\">").append(d)
                    .append("</span><span class=\"b\"><i style=\"width:").append(pct)
                    .append("%\"></i></span><span class=\"num\">").append(fmtDur(v))
                    .append("</span></div><div class=\"dim tiny\">").append(esc(insts.toString()))
                    .append("</div>");
        }

        String updated = st.updated.format(DateTimeFormatter.ofPattern("yyyy/M/d H:mm:ss"));
        String html = tpl
                .replace("{{TOTAL}}", esc(fmtDur(st.totalSess)))
                .replace("{{SESSIONS}}", String.valueOf(st.sessions))
                .replace("{{DAYCOUNT}}", String.valueOf(st.dayCount))
                .replace("{{FIRST}}", st.firstDay.isEmpty() ? "" : "（" + st.firstDay + " 起）")
                .replace("{{GAMEDAYS}}", String.valueOf((long) Math.floor(st.totalSess / MC_DAY)))
                .replace("{{TODAY}}", esc(fmtDur(st.today)))
                .replace("{{YESTERDAY}}", esc(fmtDur(st.yesterday)))
                .replace("{{WEEK7}}", esc(fmtDur(st.week7)))
                .replace("{{WEEK30}}", esc(fmtDur(st.week30)))
                .replace("{{HEAT}}", heat.toString())
                .replace("{{INST}}", instHtml.toString())
                .replace("{{SAVE}}", saveHtml.toString())
                .replace("{{DAYS}}", dayHtml.toString())
                .replace("{{UPDATED}}", esc(updated));

        try {
            writeText(PANEL, html);
        } catch (Exception e) {
            log("⚠ 面板写入失败：" + e.getMessage());
        }
    }

    // ================= 极简 JSON 解析（够用即可） =================
    static final class Json {
        private final String s;
        private int i;

        private Json(String s) { this.s = s; }

        static Object parse(String txt) {
            Json p = new Json(txt);
            Object v = p.value();
            p.ws();
            return v;
        }

        private void ws() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        }

        private Object value() {
            ws();
            if (i >= s.length()) return null;
            char c = s.charAt(i);
            switch (c) {
                case '{': return obj();
                case '[': return arr();
                case '"': return str();
                case 't': i += 4; return Boolean.TRUE;
                case 'f': i += 5; return Boolean.FALSE;
                case 'n': i += 4; return null;
                default: return num();
            }
        }

        private Map<String, Object> obj() {
            Map<String, Object> m = new LinkedHashMap<>();
            i++; // {
            ws();
            if (i < s.length() && s.charAt(i) == '}') { i++; return m; }
            while (i < s.length()) {
                ws();
                String k = str();
                ws();
                if (i < s.length() && s.charAt(i) == ':') i++;
                m.put(k, value());
                ws();
                if (i < s.length() && s.charAt(i) == ',') { i++; continue; }
                if (i < s.length() && s.charAt(i) == '}') i++;
                break;
            }
            return m;
        }

        private List<Object> arr() {
            List<Object> l = new ArrayList<>();
            i++; // [
            ws();
            if (i < s.length() && s.charAt(i) == ']') { i++; return l; }
            while (i < s.length()) {
                l.add(value());
                ws();
                if (i < s.length() && s.charAt(i) == ',') { i++; continue; }
                if (i < s.length() && s.charAt(i) == ']') i++;
                break;
            }
            return l;
        }

        private String str() {
            ws();
            if (i >= s.length() || s.charAt(i) != '"') return "";
            i++;
            StringBuilder b = new StringBuilder();
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') break;
                if (c == '\\' && i < s.length()) {
                    char e = s.charAt(i++);
                    switch (e) {
                        case 'n': b.append('\n'); break;
                        case 'r': b.append('\r'); break;
                        case 't': b.append('\t'); break;
                        case 'b': b.append('\b'); break;
                        case 'f': b.append('\f'); break;
                        case 'u':
                            if (i + 4 <= s.length()) {
                                b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                                i += 4;
                            }
                            break;
                        default: b.append(e);
                    }
                } else {
                    b.append(c);
                }
            }
            return b.toString();
        }

        private Object num() {
            int st = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
            String t = s.substring(st, i);
            if (t.isEmpty()) return 0L;
            try {
                if (t.contains(".") || t.contains("e") || t.contains("E")) return Double.parseDouble(t);
                return Long.parseLong(t);
            } catch (Exception e) {
                return 0L;
            }
        }
    }
}
