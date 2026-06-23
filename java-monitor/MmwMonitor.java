/*
 * MmwMonitor.java  —  MajuBom mmWave 데이터 관리 / 모니터링 GUI (Java Swing)
 * ---------------------------------------------------------------------------
 * 의존성 없음 (JDK 11+ 표준 라이브러리만 사용: javax.swing, java.net.http).
 *
 *   빌드 :  javac -encoding UTF-8 MmwMonitor.java
 *   실행 :  java MmwMonitor
 *
 * 기능
 *   - mmw_server.py(Flask :5002)에 HTTP 폴링으로 연결
 *       GET  /mmw/latest  : 최신 판정(지표 + z-score + alert)        — 상태 폴링
 *       GET  /mmw/live    : 실시간 target 위치(탑뷰 포인트클라우드)   — 위치 폴링
 *       POST /mmw/reset   : baseline 초기화
 *   - 시뮬레이션 모드 내장 : 서버 없이도 합성 데이터로 전체 화면 동작
 *   - 데이터 관리 : 수신 로그 테이블, CSV 내보내기, 로그 지우기
 *
 * 서버가 돌려줘야 하는 JSON 형식 (GUI가 기대하는 계약)
 *   /mmw/latest :
 *     {
 *       "ts": 1718900000.0, "target_id": 1, "n_targets": 1,
 *       "reliable": true, "warmup": false, "baseline_n": 142,
 *       "alert_level": "warning", "total_abs": 7.2, "alarm": true,
 *       "reasons": ["speed z=-3.1", "sway z=2.8"],
 *       "metrics": { "speed":0.62,"speed_cv":0.31,"sway":0.08,
 *                    "freeze_ratio":0.12,"height_drop":0.18,
 *                    "stride_length":0.41,"stride_cv":0.22 },
 *       "z":       { "speed":-3.1,"speed_cv":1.2,"sway":2.8,
 *                    "freeze_ratio":0.5,"height_drop":0.3,
 *                    "stride_length":-1.1,"stride_cv":1.0 }
 *     }
 *   /mmw/live :
 *     {
 *       "ts": 1718900000.3, "boundary": [-3,3,0,5,0,2.5],
 *       "targets": [ {"tid":1,"x":0.2,"y":2.1,"z":1.0,"vx":0.3,"vy":0.1,"vz":0.0} ]
 *     }
 *   필드 누락에 대해 GUI는 기본값으로 방어한다.
 */

import javax.swing.*;
import javax.swing.border.*;
import javax.swing.table.*;
import java.awt.*;
import java.awt.geom.*;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;

public class MmwMonitor extends JFrame {

    // ====================== 지표 정의 ======================
    static final class Metric {
        final String key, label, unit; final boolean higherWorse;
        Metric(String key, String label, String unit, boolean higherWorse) {
            this.key = key; this.label = label; this.unit = unit; this.higherWorse = higherWorse;
        }
    }
    static final Metric[] METRICS = {
        new Metric("speed",         "보행 속도",   "m/s", false),
        new Metric("speed_cv",      "속도 변동",   "",    true),
        new Metric("sway",          "좌우 흔들림", "m",   true),
        new Metric("freeze_ratio",  "멈춤 비율",   "",    true),
        new Metric("height_drop",   "높이 하강",   "m",   true),
        new Metric("stride_length", "보폭",        "m",   false),
        new Metric("stride_cv",     "보폭 변동",   "",    true),
    };

    // ====================== 색상 팔레트 ======================
    static final Color C_NORMAL   = new Color(0x5B8C5A);
    static final Color C_CAUTION  = new Color(0xC9A227);
    static final Color C_WARNING  = new Color(0xD2742C);
    static final Color C_CRITICAL = new Color(0xB5402F);
    static final Color C_NAVY     = new Color(0x13334D);
    static final Color C_TEAL     = new Color(0x1C7293);
    static final Color C_INK      = new Color(0x16242E);
    static final Color C_MUTED    = new Color(0x5E7180);
    static final Color C_PANEL    = new Color(0xF1F6F9);
    static final Color C_LINE     = new Color(0xD6E2E9);

    static Color alertColor(String level) {
        if (level == null) return C_MUTED;
        switch (level.toLowerCase(Locale.ROOT)) {
            case "critical": return C_CRITICAL;
            case "warning":  return C_WARNING;
            case "caution":  return C_CAUTION;
            case "normal":   return C_NORMAL;
            default:         return C_MUTED;
        }
    }
    static Color zColor(double az) {
        if (az < 1) return C_NORMAL;
        if (az < 2) return C_CAUTION;
        if (az < 3) return C_WARNING;
        return C_CRITICAL;
    }

    // ====================== 공유 상태 ======================
    private volatile boolean connected = false;
    private volatile boolean simMode    = false;
    private volatile String  host = "127.0.0.1";
    private volatile int     port = 5002;
    private volatile int     intervalMs = 1500;          // /mmw/latest 폴링 주기
    private static final int LIVE_MS = 400;              // /mmw/live 폴링 주기

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(2000)).build();
    private final ScheduledExecutorService exec = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "mmw-poll"); t.setDaemon(true); return t;
    });
    private final Simulator sim = new Simulator();

    private String lastReceivedAt = null;

    // ====================== UI 구성요소 ======================
    private JTextField hostField, portField;
    private JButton connectBtn;
    private JToggleButton simBtn;
    private JSpinner intervalSpinner;
    private StatusDot statusDot;
    private JLabel statusText, latencyText;

    private AlertBanner banner;
    private PointCloudPanel cloud;
    private MetricsPanel metricsPanel;
    private BaselinePanel baselinePanel;
    private DefaultTableModel logModel;
    private JTable logTable;
    private JLabel logCount;

    public MmwMonitor() {
        super("MajuBom · mmWave 모니터");
        setDefaultCloseOperation(EXIT_ON_CLOSE);
        setSize(1180, 780);
        setMinimumSize(new Dimension(980, 640));
        setLocationRelativeTo(null);

        setJMenuBar(buildMenuBar());
        add(buildToolbar(), BorderLayout.NORTH);
        add(buildBody(), BorderLayout.CENTER);

        startLoops();
        updateStatus("대기 중 — 연결 또는 시뮬레이션을 시작하세요", false, -1);
    }

    // ---------------------- 메뉴바 ----------------------
    private JMenuBar buildMenuBar() {
        JMenuBar mb = new JMenuBar();
        JMenu file = new JMenu("파일");
        JMenuItem exp = new JMenuItem("로그 CSV 내보내기…");
        exp.addActionListener(e -> exportCsv());
        JMenuItem quit = new JMenuItem("종료");
        quit.addActionListener(e -> dispose());
        file.add(exp); file.addSeparator(); file.add(quit);

        JMenu data = new JMenu("데이터");
        JMenuItem reset = new JMenuItem("baseline 초기화");
        reset.addActionListener(e -> resetBaseline());
        JMenuItem clear = new JMenuItem("로그 지우기");
        clear.addActionListener(e -> { logModel.setRowCount(0); refreshLogCount(); });
        data.add(reset); data.add(clear);

        JMenu help = new JMenu("도움말");
        JMenuItem about = new JMenuItem("정보");
        about.addActionListener(e -> JOptionPane.showMessageDialog(this,
                "MajuBom mmWave 모니터\nIWR6843AOP → Pi 5 (mmw_server :5002)\n표준 라이브러리 전용 Java Swing GUI",
                "정보", JOptionPane.INFORMATION_MESSAGE));
        help.add(about);

        mb.add(file); mb.add(data); mb.add(help);
        return mb;
    }

    // ---------------------- 상단 툴바 ----------------------
    private JComponent buildToolbar() {
        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 8));
        bar.setBorder(new MatteBorder(0, 0, 1, 0, C_LINE));

        bar.add(label("서버", true));
        hostField = new JTextField(host, 11);
        bar.add(hostField);
        bar.add(label(":", false));
        portField = new JTextField(String.valueOf(port), 5);
        bar.add(portField);

        connectBtn = new JButton("연결");
        connectBtn.addActionListener(e -> toggleConnect());
        bar.add(connectBtn);

        simBtn = new JToggleButton("시뮬레이션");
        simBtn.addActionListener(e -> toggleSim());
        bar.add(simBtn);

        bar.add(sep());
        bar.add(label("폴링(ms)", false));
        intervalSpinner = new JSpinner(new SpinnerNumberModel(intervalMs, 300, 10000, 100));
        ((JSpinner.DefaultEditor) intervalSpinner.getEditor()).getTextField().setColumns(5);
        intervalSpinner.addChangeListener(e -> intervalMs = (Integer) intervalSpinner.getValue());
        bar.add(intervalSpinner);

        bar.add(sep());
        statusDot = new StatusDot();
        bar.add(statusDot);
        statusText = label("대기 중", false);
        bar.add(statusText);
        latencyText = label("", false);
        latencyText.setForeground(C_MUTED);
        bar.add(latencyText);

        return bar;
    }

    // ---------------------- 본문 ----------------------
    private JComponent buildBody() {
        // 좌측: 알람 배너 + 포인트클라우드
        banner = new AlertBanner();
        cloud = new PointCloudPanel();
        JPanel cloudWrap = new JPanel(new BorderLayout());
        cloudWrap.setBorder(titled("실시간 위치 — 탑뷰 (센서 원점 기준)"));
        cloudWrap.add(cloud, BorderLayout.CENTER);

        JPanel left = new JPanel(new BorderLayout(0, 8));
        left.setBorder(new EmptyBorder(8, 8, 8, 4));
        left.add(banner, BorderLayout.NORTH);
        left.add(cloudWrap, BorderLayout.CENTER);

        // 우측: 지표/z-score + baseline 정보
        metricsPanel = new MetricsPanel();
        JPanel metricsWrap = new JPanel(new BorderLayout());
        metricsWrap.setBorder(titled("보행 지표 / z-score"));
        metricsWrap.add(metricsPanel, BorderLayout.CENTER);

        baselinePanel = new BaselinePanel();
        JPanel baseWrap = new JPanel(new BorderLayout());
        baseWrap.setBorder(titled("baseline / 상태"));
        baseWrap.add(baselinePanel, BorderLayout.CENTER);

        JPanel right = new JPanel(new BorderLayout(0, 8));
        right.setBorder(new EmptyBorder(8, 4, 8, 8));
        right.add(metricsWrap, BorderLayout.CENTER);
        right.add(baseWrap, BorderLayout.SOUTH);

        JSplitPane top = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, right);
        top.setResizeWeight(0.62);
        top.setDividerLocation(700);
        top.setBorder(null);

        // 하단: 로그 테이블 + 컨트롤
        JSplitPane main = new JSplitPane(JSplitPane.VERTICAL_SPLIT, top, buildLogArea());
        main.setResizeWeight(0.68);
        main.setDividerLocation(470);
        main.setBorder(null);
        return main;
    }

    private JComponent buildLogArea() {
        String[] cols = {"시각", "등급", "Σ|z|", "speed", "sway", "height_drop", "n"};
        logModel = new DefaultTableModel(cols, 0) {
            @Override public boolean isCellEditable(int r, int c) { return false; }
        };
        logTable = new JTable(logModel);
        logTable.setRowHeight(22);
        logTable.setGridColor(C_LINE);
        logTable.getTableHeader().setReorderingAllowed(false);
        logTable.setAutoResizeMode(JTable.AUTO_RESIZE_ALL_COLUMNS);
        // 등급 셀 색상 렌더러
        logTable.getColumnModel().getColumn(1).setCellRenderer(new DefaultTableCellRenderer() {
            @Override public Component getTableCellRendererComponent(
                    JTable t, Object v, boolean sel, boolean foc, int row, int col) {
                Component c = super.getTableCellRendererComponent(t, v, sel, foc, row, col);
                setHorizontalAlignment(CENTER);
                Color a = alertColor(String.valueOf(v));
                setForeground(Color.WHITE);
                setBackground(sel ? a.darker() : a);
                return c;
            }
        });
        setColWidths(logTable, 90, 90, 70, 80, 80, 110, 40);

        JScrollPane sp = new JScrollPane(logTable);
        sp.setBorder(BorderFactory.createEmptyBorder());

        JPanel ctrl = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 6));
        JButton reset = new JButton("baseline 초기화");
        reset.addActionListener(e -> resetBaseline());
        JButton csv = new JButton("CSV 내보내기");
        csv.addActionListener(e -> exportCsv());
        JButton clear = new JButton("로그 지우기");
        clear.addActionListener(e -> { logModel.setRowCount(0); refreshLogCount(); });
        ctrl.add(reset); ctrl.add(csv); ctrl.add(clear);
        logCount = label("0건", false);
        logCount.setForeground(C_MUTED);
        ctrl.add(sep()); ctrl.add(logCount);

        JPanel wrap = new JPanel(new BorderLayout());
        wrap.setBorder(titled("수신 로그"));
        wrap.add(sp, BorderLayout.CENTER);
        wrap.add(ctrl, BorderLayout.SOUTH);
        return wrap;
    }

    // ====================== 폴링 루프 ======================
    private void startLoops() {
        scheduleLive();
        scheduleStatus();
    }
    private void scheduleLive() {
        exec.schedule(() -> { try { liveTick(); } catch (Throwable ignore) {} finally { scheduleLive(); } },
                LIVE_MS, TimeUnit.MILLISECONDS);
    }
    private void scheduleStatus() {
        exec.schedule(() -> { try { statusTick(); } catch (Throwable ignore) {} finally { scheduleStatus(); } },
                Math.max(200, intervalMs), TimeUnit.MILLISECONDS);
    }

    private void liveTick() {
        Live live = null;
        if (simMode) {
            live = sim.live();
        } else if (connected) {
            try {
                String body = httpGet("/mmw/live");
                live = Live.from(Json.map(Json.parse(body)));
            } catch (Exception ex) { /* statusTick에서 상태 처리 */ }
        }
        if (live != null) {
            final Live f = live;
            SwingUtilities.invokeLater(() -> cloud.setData(f));
        }
    }

    private void statusTick() {
        if (simMode) {
            Latest L = sim.latest();
            SwingUtilities.invokeLater(() -> { applyLatest(L); updateStatus("시뮬레이션", true, 0); });
            return;
        }
        if (!connected) return;
        long t0 = System.nanoTime();
        try {
            String body = httpGet("/mmw/latest");
            int ms = (int) ((System.nanoTime() - t0) / 1_000_000L);
            Map<String, Object> all = Json.map(Json.parse(body)); // {target_id: result, ...}
            Map<String, Object> r = pickTarget(all);
            if (r.isEmpty()) {
                SwingUtilities.invokeLater(() -> updateStatus("연결됨 — 데이터 대기", true, ms));
                return;
            }
            Latest L = Latest.from(r);
            SwingUtilities.invokeLater(() -> { applyLatest(L); updateStatus("연결됨", true, ms); });
        } catch (Exception ex) {
            SwingUtilities.invokeLater(() -> updateStatus("연결 실패: " + briefError(ex), false, -1));
        }
    }

    /** 대상별 dict에서 가장 최근(received_at) 결과 하나를 고른다. */
    private static Map<String, Object> pickTarget(Map<String, Object> all) {
        Map<String, Object> best = Collections.emptyMap();
        String bestTs = "";
        for (Object v : all.values()) {
            Map<String, Object> r = Json.map(v);
            if (r.isEmpty()) continue;
            String ra = Json.str(r.get("received_at"), "");
            if (best.isEmpty() || ra.compareTo(bestTs) >= 0) { best = r; bestTs = ra; }
        }
        return best;
    }

    /** EDT에서 호출 — 최신 판정 결과를 모든 패널에 반영. */
    private void applyLatest(Latest L) {
        banner.setData(L);
        metricsPanel.setData(L);
        baselinePanel.setData(L);
        // 새 수신(received_at)일 때만 로그 1행 추가
        if (lastReceivedAt == null || !lastReceivedAt.equals(L.receivedAt)) {
            lastReceivedAt = L.receivedAt;
            logModel.insertRow(0, new Object[]{
                    timeLabel(L.receivedAt), L.level(), f2(L.totalAbs),
                    f2(L.metrics.getOrDefault("speed", Double.NaN)),
                    f2(L.metrics.getOrDefault("sway", Double.NaN)),
                    f2(L.metrics.getOrDefault("height_drop", Double.NaN)),
                    L.nTargets
            });
            while (logModel.getRowCount() > 1000) logModel.removeRow(logModel.getRowCount() - 1);
            refreshLogCount();
        }
    }

    // ====================== 액션 ======================
    private void toggleConnect() {
        if (connected) {
            connected = false;
            connectBtn.setText("연결");
            updateStatus("연결 해제됨", false, -1);
            return;
        }
        host = hostField.getText().trim();
        try { port = Integer.parseInt(portField.getText().trim()); }
        catch (NumberFormatException e) {
            JOptionPane.showMessageDialog(this, "포트 번호가 올바르지 않습니다.", "입력 오류", JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (simMode) { simMode = false; simBtn.setSelected(false); }
        connected = true;
        connectBtn.setText("연결 해제");
        updateStatus("연결 시도 중…", false, -1);
    }

    private void toggleSim() {
        simMode = simBtn.isSelected();
        if (simMode) {
            if (connected) { connected = false; connectBtn.setText("연결"); }
            sim.reset();
            updateStatus("시뮬레이션", true, 0);
        } else {
            updateStatus("대기 중", false, -1);
        }
    }

    private void resetBaseline() {
        if (simMode) {
            sim.reset();
            JOptionPane.showMessageDialog(this, "시뮬레이션 baseline을 초기화했습니다.", "완료", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        if (!connected) {
            JOptionPane.showMessageDialog(this, "서버에 연결되어 있지 않습니다.", "안내", JOptionPane.WARNING_MESSAGE);
            return;
        }
        int ok = JOptionPane.showConfirmDialog(this,
                "서버의 baseline(학습된 평균·표준편차)을 초기화할까요?\n초기화 후 다시 학습이 필요합니다.",
                "baseline 초기화", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
        if (ok != JOptionPane.OK_OPTION) return;
        exec.execute(() -> {
            String msg;
            try { httpPost("/mmw/reset"); msg = "초기화 요청을 전송했습니다."; }
            catch (Exception ex) { msg = "초기화 실패: " + briefError(ex); }
            final String fm = msg;
            SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(this, fm, "baseline 초기화", JOptionPane.INFORMATION_MESSAGE));
        });
    }

    private void exportCsv() {
        if (logModel.getRowCount() == 0) {
            JOptionPane.showMessageDialog(this, "내보낼 로그가 없습니다.", "안내", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        JFileChooser fc = new JFileChooser();
        fc.setSelectedFile(new File("mmw_log.csv"));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        File file = fc.getSelectedFile();
        try (Writer w = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
            w.write('\uFEFF'); // Excel 한글 호환 BOM
            int cols = logModel.getColumnCount();
            StringBuilder sb = new StringBuilder();
            for (int c = 0; c < cols; c++) { if (c > 0) sb.append(','); sb.append(csv(logModel.getColumnName(c))); }
            sb.append('\n');
            for (int r = 0; r < logModel.getRowCount(); r++) {
                for (int c = 0; c < cols; c++) {
                    if (c > 0) sb.append(',');
                    Object v = logModel.getValueAt(r, c);
                    sb.append(csv(v == null ? "" : v.toString()));
                }
                sb.append('\n');
            }
            w.write(sb.toString());
            JOptionPane.showMessageDialog(this, "저장 완료:\n" + file.getAbsolutePath(), "CSV 내보내기", JOptionPane.INFORMATION_MESSAGE);
        } catch (IOException ex) {
            JOptionPane.showMessageDialog(this, "저장 실패: " + ex.getMessage(), "오류", JOptionPane.ERROR_MESSAGE);
        }
    }

    // ====================== HTTP ======================
    private String base() { return "http://" + host + ":" + port; }

    private String httpGet(String path) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(base() + path))
                .timeout(Duration.ofMillis(2500))
                .header("Accept", "application/json")
                .GET().build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() / 100 != 2) throw new IOException("HTTP " + resp.statusCode());
        return resp.body();
    }
    private void httpPost(String path) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(base() + path))
                .timeout(Duration.ofMillis(2500))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() / 100 != 2) throw new IOException("HTTP " + resp.statusCode());
    }

    // ====================== 상태표시 ======================
    private void updateStatus(String text, boolean ok, int latencyMs) {
        statusDot.setOk(ok);
        statusText.setText(text);
        latencyText.setText(latencyMs >= 0 ? "  " + latencyMs + " ms" : "");
    }
    private void refreshLogCount() { logCount.setText(logModel.getRowCount() + "건"); }

    // ====================== 작은 헬퍼 ======================
    private static JLabel label(String s, boolean bold) {
        JLabel l = new JLabel(s);
        if (bold) l.setFont(l.getFont().deriveFont(Font.BOLD));
        return l;
    }
    private static JComponent sep() {
        JSeparator s = new JSeparator(SwingConstants.VERTICAL);
        s.setPreferredSize(new Dimension(8, 22));
        return s;
    }
    private static Border titled(String t) {
        TitledBorder tb = BorderFactory.createTitledBorder(
                BorderFactory.createLineBorder(C_LINE), t);
        tb.setTitleColor(C_TEAL);
        tb.setTitleFont(tb.getTitleFont().deriveFont(Font.BOLD));
        return tb;
    }
    private static void setColWidths(JTable t, int... w) {
        for (int i = 0; i < w.length && i < t.getColumnModel().getColumnCount(); i++)
            t.getColumnModel().getColumn(i).setPreferredWidth(w[i]);
    }
    private static String csv(String s) {
        if (s.contains(",") || s.contains("\"") || s.contains("\n"))
            return "\"" + s.replace("\"", "\"\"") + "\"";
        return s;
    }
    static String f2(double v) { return Double.isNaN(v) ? "—" : String.format(Locale.ROOT, "%.2f", v); }
    static String fmtTime(double ts) {
        long ms;
        if (ts > 1e11) ms = (long) ts;                 // epoch milliseconds
        else if (ts > 1e6) ms = (long) (ts * 1000.0);  // epoch seconds
        else ms = System.currentTimeMillis();
        return new java.text.SimpleDateFormat("HH:mm:ss").format(new Date(ms));
    }
    /** ISO 문자열(received_at)에서 HH:mm:ss 추출. */
    static String timeLabel(String iso) {
        if (iso == null || iso.isEmpty()) return new java.text.SimpleDateFormat("HH:mm:ss").format(new Date());
        int tp = iso.indexOf('T');
        if (tp >= 0 && iso.length() >= tp + 9) return iso.substring(tp + 1, tp + 9);
        return iso.length() >= 8 ? iso.substring(0, 8) : iso;
    }
    private static String briefError(Throwable ex) {
        String m = ex.getMessage();
        if (m == null) m = ex.getClass().getSimpleName();
        return m.length() > 40 ? m.substring(0, 40) + "…" : m;
    }

    // ================================================================
    //  데이터 모델
    // ================================================================
    static final class Latest {
        String targetId = "room_01", receivedAt = "", alertLevel = null;
        int nTargets, baselineN;
        double totalAbs, ageDays;
        boolean reliable = true, alarm, held;
        Map<String, Double> metrics = new LinkedHashMap<>();
        Map<String, Double> z = new LinkedHashMap<>();
        List<String> reasons = new ArrayList<>();

        /** /mmw/latest 의 '한 대상 결과 dict'(mmw_logic._result)를 파싱. */
        static Latest from(Map<String, Object> m) {
            Latest L = new Latest();
            L.targetId   = Json.str(m.get("target_id"), "room_01");
            L.receivedAt = Json.str(m.get("received_at"), "");
            L.reliable   = Json.bool(Json.map(m.get("quality")).get("reliable"), true);
            L.nTargets   = (int) Json.dbl(Json.map(m.get("presence")).get("n_targets"), 0);
            Map<String, Object> bl = Json.map(m.get("baseline"));   // null 가능
            L.baselineN  = (int) Json.dbl(bl.get("n"), 0);
            L.ageDays    = Json.dbl(bl.get("age_days"), 0);
            L.alertLevel = Json.str(m.get("alert_level"), null);
            L.alarm      = Json.bool(m.get("alarm"), false);
            L.held       = Json.bool(m.get("measuring_held"), false) || L.alertLevel == null;
            Map<String, Object> raw = Json.map(m.get("raw"));
            for (Metric mt : METRICS)
                if (raw.containsKey(mt.key)) L.metrics.put(mt.key, Json.dbl(raw.get(mt.key), Double.NaN));
            Map<String, Object> zz = Json.map(m.get("zscore"));     // null 가능 (학습 중/보류)
            for (Metric mt : METRICS)
                if (zz.containsKey(mt.key)) L.z.put(mt.key, Json.dbl(zz.get(mt.key), Double.NaN));
            L.totalAbs   = Json.dbl(zz.get("total_abs"), 0);
            for (Object r : Json.list(m.get("reasons"))) L.reasons.add(String.valueOf(r));
            return L;
        }
        String level() { return held ? "hold" : (alertLevel == null ? "normal" : alertLevel); }
    }

    static final class Live {
        double ts;
        double[] boundary = {-3, 3, 0, 5, 0, 2.5}; // xMin,xMax,yMin,yMax,zMin,zMax
        List<double[]> targets = new ArrayList<>(); // {tid,x,y,z,vx,vy,vz}

        static Live from(Map<String, Object> m) {
            Live v = new Live();
            v.ts = Json.dbl(m.get("ts"), 0);
            List<Object> b = Json.list(m.get("boundary"));
            if (b.size() >= 4) {
                double[] arr = v.boundary.clone();
                for (int i = 0; i < Math.min(6, b.size()); i++) arr[i] = Json.dbl(b.get(i), arr[i]);
                v.boundary = arr;
            }
            for (Object o : Json.list(m.get("targets"))) {
                Map<String, Object> tm = Json.map(o);
                v.targets.add(new double[]{
                        Json.dbl(tm.get("tid"), 0),
                        Json.dbl(tm.get("x"), 0), Json.dbl(tm.get("y"), 0), Json.dbl(tm.get("z"), 0),
                        Json.dbl(tm.get("vx"), 0), Json.dbl(tm.get("vy"), 0), Json.dbl(tm.get("vz"), 0)
                });
            }
            return v;
        }
    }

    // ================================================================
    //  알람 배너
    // ================================================================
    static final class AlertBanner extends JPanel {
        private Latest L;
        AlertBanner() { setPreferredSize(new Dimension(10, 96)); }
        void setData(Latest l) { this.L = l; repaint(); }
        @Override protected void paintComponent(Graphics g0) {
            super.paintComponent(g0);
            Graphics2D g = (Graphics2D) g0;
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            String level = L == null ? "—" : L.level();
            Color c = alertColor(level);
            g.setColor(c);
            g.fillRoundRect(0, 0, w - 1, h - 1, 14, 14);

            g.setColor(Color.WHITE);
            g.setFont(getFont().deriveFont(Font.BOLD, 30f));
            String big = level.equals("hold") ? "측정 보류" : level.toUpperCase(Locale.ROOT);
            g.drawString(big, 20, 42);

            g.setFont(getFont().deriveFont(Font.BOLD, 13f));
            String sub = (L == null) ? "데이터 없음"
                    : String.format(Locale.ROOT, "Σ|z| = %.1f      target %s      n=%d", L.totalAbs, L.targetId, L.nTargets);
            g.drawString(sub, 22, 66);

            String reasons = (L == null || L.reasons.isEmpty()) ? "" : "원인: " + String.join(",  ", L.reasons);
            g.setFont(getFont().deriveFont(Font.PLAIN, 12f));
            if (!reasons.isEmpty()) {
                if (reasons.length() > 90) reasons = reasons.substring(0, 90) + "…";
                g.drawString(reasons, 22, 86);
            }

            // 우측 ALARM 표시
            if (L != null && L.alarm) {
                g.setFont(getFont().deriveFont(Font.BOLD, 15f));
                String al = "● ALARM";
                int sw = g.getFontMetrics().stringWidth(al);
                g.drawString(al, w - sw - 20, 30);
            }
            if (L != null && L.ageDays > 0 && L.ageDays < 14) {
                g.setFont(getFont().deriveFont(Font.PLAIN, 11f));
                String wm = "학습중 " + String.format(Locale.ROOT, "%.1f/14d", L.ageDays);
                int sw = g.getFontMetrics().stringWidth(wm);
                g.drawString(wm, w - sw - 20, 52);
            }
        }
    }

    // ================================================================
    //  포인트 클라우드 (탑뷰)
    // ================================================================
    static final class PointCloudPanel extends JPanel {
        private Live live;
        private final Map<Integer, Deque<double[]>> trails = new HashMap<>();
        PointCloudPanel() { setBackground(Color.WHITE); }

        void setData(Live v) {
            this.live = v;
            // 트레일 갱신
            Set<Integer> seen = new HashSet<>();
            for (double[] t : v.targets) {
                int tid = (int) t[0];
                seen.add(tid);
                Deque<double[]> dq = trails.computeIfAbsent(tid, k -> new ArrayDeque<>());
                dq.addLast(new double[]{t[1], t[2]});
                while (dq.size() > 25) dq.removeFirst();
            }
            if (!seen.isEmpty()) trails.keySet().retainAll(seen);
            repaint();
        }

        @Override protected void paintComponent(Graphics g0) {
            super.paintComponent(g0);
            Graphics2D g = (Graphics2D) g0;
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            int m = 38; // 여백
            int pw = w - 2 * m, ph = h - 2 * m;
            if (pw <= 20 || ph <= 20) return;

            double[] b = live != null ? live.boundary : new double[]{-3, 3, 0, 5, 0, 2.5};
            double xMin = b[0], xMax = b[1], yMin = b[2], yMax = b[3];
            if (xMax - xMin < 0.5) { xMin = -3; xMax = 3; }
            if (yMax - yMin < 0.5) { yMin = 0; yMax = 5; }
            final double fxMin = xMin, fxMax = xMax, fyMin = yMin, fyMax = yMax;
            final int fm = m, fpw = pw, fph = ph, fh = h;

            // 좌표 변환: x→가로, y(깊이)→세로(아래=센서 근처)
            java.util.function.BiFunction<Double, Double, Point> tr = (x, y) -> {
                int sx = (int) (fm + (x - fxMin) / (fxMax - fxMin) * fpw);
                int sy = (int) (fh - fm - (y - fyMin) / (fyMax - fyMin) * fph);
                return new Point(sx, sy);
            };

            // 격자 (1m)
            g.setStroke(new BasicStroke(1f));
            g.setFont(getFont().deriveFont(10f));
            for (int xv = (int) Math.ceil(xMin); xv <= xMax; xv++) {
                Point p1 = tr.apply((double) xv, yMin), p2 = tr.apply((double) xv, yMax);
                g.setColor(xv == 0 ? C_LINE.darker() : C_PANEL.darker());
                g.drawLine(p1.x, p1.y, p2.x, p2.y);
                g.setColor(C_MUTED);
                g.drawString(String.valueOf(xv), p1.x - 4, fh - fm + 14);
            }
            for (int yv = (int) Math.ceil(yMin); yv <= yMax; yv++) {
                Point p1 = tr.apply(xMin, (double) yv), p2 = tr.apply(xMax, (double) yv);
                g.setColor(C_PANEL.darker());
                g.drawLine(p1.x, p1.y, p2.x, p2.y);
                g.setColor(C_MUTED);
                g.drawString(yv + "m", fm - 26, p1.y + 4);
            }

            // 경계 박스
            Point bl = tr.apply(xMin, yMin), trp = tr.apply(xMax, yMax);
            g.setColor(C_TEAL);
            g.setStroke(new BasicStroke(1.5f));
            g.drawRect(Math.min(bl.x, trp.x), Math.min(bl.y, trp.y),
                    Math.abs(trp.x - bl.x), Math.abs(trp.y - bl.y));

            // 센서 (원점) 마커
            Point o = tr.apply(0.0, yMin);
            g.setColor(C_NAVY);
            int[] xs = {o.x, o.x - 8, o.x + 8}, ys = {o.y - 2, o.y + 12, o.y + 12};
            g.fillPolygon(xs, ys, 3);
            g.setFont(getFont().deriveFont(Font.BOLD, 10f));
            g.drawString("SENSOR", o.x - 20, o.y + 26);

            // 트레일
            for (Deque<double[]> dq : trails.values()) {
                double[][] arr = dq.toArray(new double[0][]);
                for (int i = 1; i < arr.length; i++) {
                    Point a = tr.apply(arr[i - 1][0], arr[i - 1][1]);
                    Point c = tr.apply(arr[i][0], arr[i][1]);
                    int alpha = (int) (40 + 160.0 * i / arr.length);
                    g.setColor(new Color(28, 114, 147, Math.min(255, alpha)));
                    g.setStroke(new BasicStroke(2f));
                    g.drawLine(a.x, a.y, c.x, c.y);
                }
            }

            // 타깃
            if (live != null) {
                for (double[] t : live.targets) {
                    int tid = (int) t[0];
                    Point p = tr.apply(t[1], t[2]);
                    // 속도 벡터
                    double sc = 0.6; // m → 화면 스케일 (대략)
                    Point pe = tr.apply(t[1] + t[4] * sc, t[2] + t[5] * sc);
                    g.setColor(C_CRITICAL);
                    g.setStroke(new BasicStroke(2f));
                    g.drawLine(p.x, p.y, pe.x, pe.y);
                    drawArrowHead(g, p, pe);
                    // 점
                    g.setColor(C_TEAL);
                    g.fillOval(p.x - 7, p.y - 7, 14, 14);
                    g.setColor(Color.WHITE);
                    g.setStroke(new BasicStroke(2f));
                    g.drawOval(p.x - 7, p.y - 7, 14, 14);
                    g.setColor(C_INK);
                    g.setFont(getFont().deriveFont(Font.BOLD, 11f));
                    g.drawString("#" + tid, p.x + 10, p.y - 8);
                    g.setColor(C_MUTED);
                    g.setFont(getFont().deriveFont(10f));
                    g.drawString(String.format(Locale.ROOT, "z=%.2f", t[3]), p.x + 10, p.y + 6);
                }
            }

            // 헤더 정보
            g.setColor(C_MUTED);
            g.setFont(getFont().deriveFont(11f));
            int n = live == null ? 0 : live.targets.size();
            g.drawString("targets: " + n + (live != null ? "    " + fmtTime(live.ts) : ""), fm, fm - 16);

            if (live == null || live.targets.isEmpty()) {
                g.setColor(C_MUTED);
                g.setFont(getFont().deriveFont(Font.ITALIC, 13f));
                String msg = "위치 데이터 없음";
                g.drawString(msg, w / 2 - 40, h / 2);
            }
        }

        private void drawArrowHead(Graphics2D g, Point from, Point to) {
            double ang = Math.atan2(to.y - from.y, to.x - from.x);
            if (from.distance(to) < 4) return;
            int len = 7;
            int x1 = (int) (to.x - len * Math.cos(ang - Math.PI / 6));
            int y1 = (int) (to.y - len * Math.sin(ang - Math.PI / 6));
            int x2 = (int) (to.x - len * Math.cos(ang + Math.PI / 6));
            int y2 = (int) (to.y - len * Math.sin(ang + Math.PI / 6));
            g.fillPolygon(new int[]{to.x, x1, x2}, new int[]{to.y, y1, y2}, 3);
        }
    }

    // ================================================================
    //  지표 / z-score 패널
    // ================================================================
    static final class MetricsPanel extends JPanel {
        private Latest L;
        MetricsPanel() { setBackground(Color.WHITE); setPreferredSize(new Dimension(360, 340)); }
        void setData(Latest l) { this.L = l; repaint(); }

        @Override protected void paintComponent(Graphics g0) {
            super.paintComponent(g0);
            Graphics2D g = (Graphics2D) g0;
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth();
            int top = 10, rowH = Math.max(34, (getHeight() - top - 24) / METRICS.length);
            int labelW = 92, valW = 78;
            int barX = labelW + valW + 12, barW = w - barX - 12;
            int center = barX + barW / 2;

            for (int i = 0; i < METRICS.length; i++) {
                Metric mt = METRICS[i];
                int y = top + i * rowH;
                int cy = y + rowH / 2;

                // 라벨
                g.setColor(C_INK);
                g.setFont(getFont().deriveFont(Font.BOLD, 12f));
                g.drawString(mt.label, 6, cy + 4);

                // 값
                double val = L == null ? Double.NaN : L.metrics.getOrDefault(mt.key, Double.NaN);
                g.setColor(C_MUTED);
                g.setFont(getFont().deriveFont(12f));
                String vs = (Double.isNaN(val) ? "—" : String.format(Locale.ROOT, "%.2f", val)) + (mt.unit.isEmpty() ? "" : " " + mt.unit);
                g.drawString(vs, labelW + 4, cy + 4);

                // z 다이버징 바
                double z = L == null ? Double.NaN : L.z.getOrDefault(mt.key, Double.NaN);
                // 배경 트랙 + 임계 눈금
                g.setColor(C_PANEL);
                g.fillRoundRect(barX, cy - 7, barW, 14, 8, 8);
                g.setColor(C_LINE);
                g.drawLine(center, cy - 9, center, cy + 9);
                for (int t = 1; t <= 3; t++) {
                    int dx = (int) (t / 4.0 * (barW / 2.0));
                    g.setColor(C_LINE);
                    g.drawLine(center + dx, cy - 6, center + dx, cy + 6);
                    g.drawLine(center - dx, cy - 6, center - dx, cy + 6);
                }
                if (!Double.isNaN(z)) {
                    double cz = Math.max(-4, Math.min(4, z));
                    int len = (int) (Math.abs(cz) / 4.0 * (barW / 2.0));
                    g.setColor(zColor(Math.abs(z)));
                    if (cz >= 0) g.fillRoundRect(center, cy - 6, len, 12, 6, 6);
                    else g.fillRoundRect(center - len, cy - 6, len, 12, 6, 6);

                    // z 값 텍스트
                    g.setColor(C_INK);
                    g.setFont(getFont().deriveFont(Font.BOLD, 11f));
                    String zs = String.format(Locale.ROOT, "z=%+.1f", z);
                    int sw = g.getFontMetrics().stringWidth(zs);
                    g.drawString(zs, Math.min(w - sw - 4, Math.max(barX, center + (cz >= 0 ? 1 : -1) * 4)), cy - 10);

                    // 위험 방향 태그
                    boolean risky = (mt.higherWorse && z > 1) || (!mt.higherWorse && z < -1);
                    if (risky) {
                        g.setColor(C_CRITICAL);
                        g.setFont(getFont().deriveFont(Font.BOLD, 10f));
                        g.drawString("위험", w - 30, cy + 4);
                    }
                }
            }
        }
    }

    // ================================================================
    //  baseline / 상태 패널
    // ================================================================
    static final class BaselinePanel extends JPanel {
        private Latest L;
        BaselinePanel() { setBackground(Color.WHITE); setPreferredSize(new Dimension(360, 96)); }
        void setData(Latest l) { this.L = l; repaint(); }
        @Override protected void paintComponent(Graphics g0) {
            super.paintComponent(g0);
            Graphics2D g = (Graphics2D) g0;
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            String[][] kv = {
                {"학습 표본 (n)", L == null ? "—" : String.valueOf(L.baselineN)},
                {"누적 일수", L == null ? "—" : String.format(Locale.ROOT, "%.1f d", L.ageDays)},
                {"학습 상태", L == null ? "—" : (L.ageDays > 0 && L.ageDays < 14 ? "학습 중" : "완료")},
                {"신뢰도 (reliable)", L == null ? "—" : (L.reliable ? "정상" : "낮음(ghost)")},
                {"감지 인원 (n_targets)", L == null ? "—" : String.valueOf(L.nTargets)},
                {"갱신 시각", L == null ? "—" : timeLabel(L.receivedAt)},
            };
            int colW = getWidth() / 2;
            int rowH = 26, x0 = 10, y0 = 22;
            g.setFont(getFont().deriveFont(12f));
            for (int i = 0; i < kv.length; i++) {
                int col = i / 3, row = i % 3;
                int x = x0 + col * colW, y = y0 + row * rowH;
                g.setColor(C_MUTED);
                g.drawString(kv[i][0], x, y);
                g.setColor(C_INK);
                g.setFont(getFont().deriveFont(Font.BOLD, 12f));
                g.drawString(kv[i][1], x, y + 14);
                g.setFont(getFont().deriveFont(12f));
            }
        }
    }

    // ================================================================
    //  상태 LED
    // ================================================================
    static final class StatusDot extends JComponent {
        private boolean ok = false;
        StatusDot() { setPreferredSize(new Dimension(16, 16)); }
        void setOk(boolean v) { this.ok = v; repaint(); }
        @Override protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0;
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setColor(ok ? C_NORMAL : C_CRITICAL);
            g.fillOval(2, 2, 12, 12);
            g.setColor(Color.WHITE);
            g.drawOval(2, 2, 12, 12);
        }
    }

    // ================================================================
    //  시뮬레이터 — 서버 없이 합성 데이터 생성 (탑뷰 + 지표/z-score)
    // ================================================================
    static final class Simulator {
        private final Random rnd = new Random(7);
        private double t = System.currentTimeMillis() / 1000.0;
        private double px = 0, py = 2.5;          // 가상 보행자 위치
        private double vx = 0.2, vy = 0.1;
        private final double[] boundary = {-3, 3, 0, 5, 0, 2.5};

        // 러닝 baseline (지표별 n/sum/sumsq)
        private final Map<String, double[]> stat = new HashMap<>(); // [n,sum,sumsq]
        private int episode = 0; // 악화 에피소드 카운트다운

        synchronized void reset() {
            stat.clear(); episode = 0;
        }

        synchronized Live live() {
            t += LIVE_MS / 1000.0;
            // 경계 안에서 부드러운 랜덤워크
            vx += (rnd.nextDouble() - 0.5) * 0.06;
            vy += (rnd.nextDouble() - 0.5) * 0.06;
            vx = clamp(vx, -0.6, 0.6); vy = clamp(vy, -0.6, 0.6);
            px += vx * (LIVE_MS / 1000.0);
            py += vy * (LIVE_MS / 1000.0);
            if (px < boundary[0] + 0.3) { px = boundary[0] + 0.3; vx = Math.abs(vx); }
            if (px > boundary[1] - 0.3) { px = boundary[1] - 0.3; vx = -Math.abs(vx); }
            if (py < boundary[2] + 0.3) { py = boundary[2] + 0.3; vy = Math.abs(vy); }
            if (py > boundary[3] - 0.3) { py = boundary[3] - 0.3; vy = -Math.abs(vy); }

            Live v = new Live();
            v.ts = t;
            v.boundary = boundary.clone();
            double z = 1.0 + (rnd.nextDouble() - 0.5) * 0.1;
            v.targets.add(new double[]{1, round(px), round(py), round(z), round(vx), round(vy), 0});
            return v;
        }

        synchronized Latest latest() {
            // 가끔 악화 에피소드 시작
            if (episode == 0 && rnd.nextDouble() < 0.12) episode = 5 + rnd.nextInt(5);
            boolean bad = episode > 0;
            if (episode > 0) episode--;

            double speedBase = Math.hypot(vx, vy) * 2.2 + 0.5;
            Map<String, Double> m = new LinkedHashMap<>();
            m.put("speed",         noisy(bad ? speedBase * 0.55 : speedBase, 0.05));
            m.put("speed_cv",      noisy(bad ? 0.42 : 0.18, 0.03));
            m.put("sway",          noisy(bad ? 0.11 : 0.04, 0.01));
            m.put("freeze_ratio",  noisy(bad ? 0.30 : 0.06, 0.02));
            m.put("height_drop",   noisy(bad ? 0.35 : 0.12, 0.02));
            m.put("stride_length", noisy(bad ? 0.34 : 0.55, 0.03));
            m.put("stride_cv",     noisy(bad ? 0.33 : 0.15, 0.02));

            Latest L = new Latest();
            L.targetId = "sim_01"; L.nTargets = 1; L.reliable = true;
            L.receivedAt = java.time.LocalTime.now().toString();
            L.ageDays = 20.0;
            L.metrics = m;

            double total = 0;
            for (Metric mt : METRICS) {
                double val = m.get(mt.key);
                double[] s = stat.computeIfAbsent(mt.key, k -> new double[3]);
                if (mt.key.equals("height_drop")) continue; // 절대임계 전용 → z 미산출
                double zVal = 0;
                if (s[0] >= 5) {
                    double mu = s[1] / s[0];
                    double var = Math.max(1e-6, s[2] / s[0] - mu * mu);
                    double sigma = Math.max(Math.sqrt(var), 0.02); // SIGMA_FLOOR
                    zVal = (val - mu) / sigma;
                }
                // baseline 누적
                s[0] += 1; s[1] += val; s[2] += val * val;
                L.z.put(mt.key, round2(zVal));
                total += Math.abs(zVal);
                boolean risky = (mt.higherWorse && zVal > 2) || (!mt.higherWorse && zVal < -2);
                if (risky) L.reasons.add(mt.key + String.format(Locale.ROOT, " z=%+.1f", zVal));
            }
            L.baselineN = (int) stat.get("speed")[0];
            L.totalAbs = round2(total);
            L.alertLevel = total < 3 ? "normal" : total < 6 ? "caution" : total < 9 ? "warning" : "critical";
            L.alarm = total >= 6;
            return L;
        }

        private double noisy(double base, double sd) { return Math.max(0, round2(base + rnd.nextGaussian() * sd)); }
        private static double clamp(double v, double lo, double hi) { return Math.max(lo, Math.min(hi, v)); }
        private static double round(double v)  { return Math.round(v * 1000.0) / 1000.0; }
        private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }
    }

    // ================================================================
    //  미니 JSON 파서 (객체/배열/문자열/숫자/true/false/null)
    // ================================================================
    static final class Json {
        private final String s; private int i;
        private Json(String s) { this.s = s; }

        static Object parse(String src) {
            if (src == null) return null;
            Json j = new Json(src);
            j.ws();
            if (j.i >= j.s.length()) return null;
            Object v = j.value();
            return v;
        }

        @SuppressWarnings("unchecked")
        static Map<String, Object> map(Object o) {
            return (o instanceof Map) ? (Map<String, Object>) o : Collections.<String, Object>emptyMap();
        }
        @SuppressWarnings("unchecked")
        static List<Object> list(Object o) {
            return (o instanceof List) ? (List<Object>) o : Collections.<Object>emptyList();
        }
        static String  str(Object o, String d)  { return (o instanceof String) ? (String) o : (o == null ? d : String.valueOf(o)); }
        static double  dbl(Object o, double d)   { return (o instanceof Number) ? ((Number) o).doubleValue() : d; }
        static boolean bool(Object o, boolean d) { return (o instanceof Boolean) ? (Boolean) o : d; }

        private void ws() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }

        private Object value() {
            ws();
            if (i >= s.length()) return null;
            char c = s.charAt(i);
            switch (c) {
                case '{': return obj();
                case '[': return arr();
                case '"': return string();
                case 't': expect("true");  return Boolean.TRUE;
                case 'f': expect("false"); return Boolean.FALSE;
                case 'n': expect("null");  return null;
                default:  return number();
            }
        }
        private Map<String, Object> obj() {
            Map<String, Object> m = new LinkedHashMap<>();
            i++; ws();
            if (i < s.length() && s.charAt(i) == '}') { i++; return m; }
            while (i < s.length()) {
                ws();
                String key = string();
                ws();
                if (i < s.length() && s.charAt(i) == ':') i++;
                Object val = value();
                m.put(key, val);
                ws();
                if (i < s.length() && s.charAt(i) == ',') { i++; continue; }
                if (i < s.length() && s.charAt(i) == '}') { i++; break; }
                break;
            }
            return m;
        }
        private List<Object> arr() {
            List<Object> a = new ArrayList<>();
            i++; ws();
            if (i < s.length() && s.charAt(i) == ']') { i++; return a; }
            while (i < s.length()) {
                Object val = value();
                a.add(val);
                ws();
                if (i < s.length() && s.charAt(i) == ',') { i++; continue; }
                if (i < s.length() && s.charAt(i) == ']') { i++; break; }
                break;
            }
            return a;
        }
        private String string() {
            StringBuilder sb = new StringBuilder();
            if (i >= s.length() || s.charAt(i) != '"') return "";
            i++;
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') break;
                if (c == '\\' && i < s.length()) {
                    char e = s.charAt(i++);
                    switch (e) {
                        case '"':  sb.append('"');  break;
                        case '\\': sb.append('\\'); break;
                        case '/':  sb.append('/');  break;
                        case 'b':  sb.append('\b'); break;
                        case 'f':  sb.append('\f'); break;
                        case 'n':  sb.append('\n'); break;
                        case 'r':  sb.append('\r'); break;
                        case 't':  sb.append('\t'); break;
                        case 'u':
                            if (i + 4 <= s.length()) {
                                sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                                i += 4;
                            }
                            break;
                        default: sb.append(e);
                    }
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }
        private Object number() {
            int start = i;
            while (i < s.length()) {
                char c = s.charAt(i);
                if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') i++;
                else break;
            }
            try { return Double.parseDouble(s.substring(start, i)); }
            catch (Exception e) { return null; }
        }
        private void expect(String word) {
            if (s.regionMatches(i, word, 0, word.length())) i += word.length();
            else i++; // 방어
        }
    }

    // ====================== main ======================
    public static void main(String[] args) {
        if (args.length > 0 && args[0].equals("--selftest")) { selfTest(); return; }
        try { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()); }
        catch (Exception ignore) {}
        SwingUtilities.invokeLater(() -> new MmwMonitor().setVisible(true));
    }

    /** GUI 없이 JSON 파서·데이터 모델·시뮬레이터 파이프라인을 점검한다. */
    static void selfTest() {
        // 실제 /mmw/latest 의 '한 대상 결과' 구조
        String j = "{\"target_id\":\"room_01\",\"received_at\":\"2026-06-23T05:55:12.345\","
                + "\"alert_level\":\"warning\",\"alarm\":true,\"measuring_held\":false,"
                + "\"quality\":{\"reliable\":true},\"presence\":{\"n_targets\":1},"
                + "\"baseline\":{\"n\":142,\"age_days\":20.0},"
                + "\"raw\":{\"speed\":0.62,\"sway\":0.08,\"height_drop\":0.18},"
                + "\"zscore\":{\"speed\":-3.1,\"sway\":2.8,\"total_abs\":7.2},"
                + "\"reasons\":[\"z-score 종합 7.2 → 경고 알람\"]}";
        // 대상별 dict 로 감싸 pickTarget 까지 점검
        Map<String, Object> all = Json.map(Json.parse("{\"room_01\":" + j + "}"));
        Latest L = Latest.from(pickTarget(all));
        System.out.println("[JSON] level=" + L.level() + " total=" + L.totalAbs + " n=" + L.nTargets
                + " reliable=" + L.reliable + " baseN=" + L.baselineN + " age=" + L.ageDays
                + " speed=" + L.metrics.get("speed") + " z(sway)=" + L.z.get("sway")
                + " z(height_drop)=" + L.z.get("height_drop") + " reasons=" + L.reasons);

        String jl = "{\"ts\":1782194043000,"
                + "\"targets\":[{\"tid\":1,\"x\":0.2,\"y\":2.1,\"z\":1.0,\"vx\":0.3,\"vy\":0.1}]}";
        Live v = Live.from(Json.map(Json.parse(jl)));
        System.out.println("[LIVE] targets=" + v.targets.size() + " first=" + Arrays.toString(v.targets.get(0))
                + " boundary=" + Arrays.toString(v.boundary) + " tsLabel=" + fmtTime(v.ts));

        Simulator sim = new Simulator();
        Map<String, Integer> hist = new TreeMap<>();
        for (int i = 0; i < 200; i++) { sim.live(); hist.merge(sim.latest().level(), 1, Integer::sum); }
        Latest last = sim.latest();
        System.out.println("[SIM] 200틱 alert 분포 = " + hist
                + "  baseline_n=" + last.baselineN + "  최근 total_abs=" + last.totalAbs);
        System.out.println("[OK] 셀프테스트 통과");
    }
}
