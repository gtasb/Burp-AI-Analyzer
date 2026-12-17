package com.ai.analyzer.graph;

import com.ai.analyzer.graph.GraphTypes.Edge;
import com.ai.analyzer.graph.GraphTypes.EdgeType;
import com.ai.analyzer.graph.GraphTypes.Evidence;
import com.ai.analyzer.graph.GraphTypes.FactStatus;
import com.ai.analyzer.graph.GraphTypes.Node;
import com.ai.analyzer.graph.GraphTypes.NodeType;
import com.google.gson.Gson;
import com.google.gson.JsonParser;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 资产图谱的 SQLite 存储层（TODO2 §9/§10）。
 *
 * <p>四张表：graph_roots / graph_nodes / graph_edges / graph_evidence。
 * 去重由 canonical key 的唯一约束保证：节点 (root_id,type,canonical_key)，
 * 边 (root_id,source,target,relation_type)。所有写入走同一连接 + synchronized，
 * 满足低写入频率的 HTTP 观测场景；single-writer 保证一致性。
 */
public class GraphDatabase implements AutoCloseable {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
    private static final Gson GSON = new Gson();

    private final Connection conn;
    private final String dbPath;

    public GraphDatabase(String dbPath) throws SQLException {
        this.dbPath = dbPath;
        try {
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException e) {
            throw new SQLException("SQLite JDBC 驱动缺失", e);
        }
        java.io.File parent = new java.io.File(dbPath).getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        this.conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        try {
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA busy_timeout=5000");
                st.execute("PRAGMA journal_mode=WAL");
                st.execute("PRAGMA foreign_keys=ON");
            }
            createSchema();
            repairCorruptEdgesOnce();
        } catch (SQLException | RuntimeException e) {
            // 初始化失败也要释放句柄：否则 Windows 下项目目录无法移动/删除
            try {
                conn.close();
            } catch (SQLException ignored) {
            }
            throw e;
        }
    }

    /**
     * PRAGMA user_version：1 = 历史脏边修复已完成（旧版，先删边后删孤儿参数，会留下悬空边）；
     * 2 = 修正后的修复（先删孤儿参数再删边）+ 证据去重。v1 库会再跑一次修正后的修复。
     */
    static final int SCHEMA_REPAIRED_VERSION = 2;

    /** 修复只需跑一次：切项目会频繁开库，大库每次全表扫描代价太高。 */
    private void repairCorruptEdgesOnce() throws SQLException {
        int version;
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("PRAGMA user_version")) {
            version = rs.next() ? rs.getInt(1) : 0;
        }
        if (version >= SCHEMA_REPAIRED_VERSION) {
            return;
        }
        boolean auto = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            repairCorruptEdges();
            dedupeEvidence();
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA user_version=" + SCHEMA_REPAIRED_VERSION);
            }
            conn.commit();
        } catch (SQLException | RuntimeException e) {
            conn.rollback();
            throw e;
        } finally {
            conn.setAutoCommit(auto);
        }
    }

    /**
     * 清理历史版本写入的脏边：端点与边不属于同一 root，或自环。
     *
     * <p>旧实现依赖 {@code getGeneratedKeys()} 解析 ON CONFLICT UPDATE 的节点 id，
     * SQLite 会返回连接上上一次 INSERT 的 rowid，导致边指向其他 root 的节点/自环。
     * 节点本身是正确的，删除这些边后由后续流量重新观测即可。
     */
    private void repairCorruptEdges() throws SQLException {
        int deletedEdges;
        int deletedParams;
        try (Statement st = conn.createStatement()) {
            // 顺序很重要：先删孤儿参数，再删边——反过来会留下指向已删参数的悬空边。
            // 参数节点的 canonical key 形如 "<interfaceId>|location|name"。旧 id 错误会让 key
            // 指向别的 root 的节点，留下永远挂不上的孤儿参数；下次观测会按正确 id 重建。
            deletedParams = st.executeUpdate("""
                    DELETE FROM graph_nodes
                    WHERE type='PARAMETER'
                      AND canonical_key GLOB '[0-9]*|*'
                      AND NOT EXISTS (
                        SELECT 1 FROM graph_nodes i
                        WHERE i.type='INTERFACE'
                          AND i.root_id = graph_nodes.root_id
                          AND i.id = CAST(substr(graph_nodes.canonical_key, 1,
                                                instr(graph_nodes.canonical_key, '|') - 1) AS INTEGER)
                      )
                    """);
            deletedEdges = st.executeUpdate("""
                    DELETE FROM graph_edges
                    WHERE source_node_id = target_node_id
                       OR NOT EXISTS (SELECT 1 FROM graph_nodes n
                                      WHERE n.id = graph_edges.source_node_id AND n.root_id = graph_edges.root_id)
                       OR NOT EXISTS (SELECT 1 FROM graph_nodes n
                                      WHERE n.id = graph_edges.target_node_id AND n.root_id = graph_edges.root_id)
                    """);
            // 已删节点的证据行一并清理
            st.executeUpdate("""
                    DELETE FROM graph_evidence
                    WHERE node_id IS NOT NULL
                      AND NOT EXISTS (SELECT 1 FROM graph_nodes n WHERE n.id = graph_evidence.node_id)
                    """);
        }
        if (deletedEdges > 0 || deletedParams > 0) {
            com.ai.analyzer.util.DebugContext.log("GraphDatabase", "corrupt_graph_data_removed",
                    java.util.Map.of("edges", String.valueOf(deletedEdges),
                            "parameters", String.valueOf(deletedParams), "db", dbPath));
        }
    }

    /** 历史库里同一 (root,node,source_type,summary) 的证据每次观测一行；只保留最新一行。 */
    private void dedupeEvidence() throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("""
                    DELETE FROM graph_evidence WHERE id NOT IN (
                      SELECT MAX(id) FROM graph_evidence GROUP BY root_id, node_id, source_type, summary)
                    """);
        }
    }

    /**
     * 在一个事务内执行多步写入（同一把对象锁内，其他线程的写不会插进来）。
     * 已在事务中时直接执行（可嵌套）；异常回滚整个事务，不会留下半截写入。
     */
    public synchronized <T> T inTransaction(java.util.function.Supplier<T> work) {
        boolean outer;
        try {
            outer = conn.getAutoCommit();
        } catch (SQLException e) {
            throw failure("transaction begin failed: " + e.getMessage(), e);
        }
        if (!outer) {
            return work.get();
        }
        try {
            conn.setAutoCommit(false);
        } catch (SQLException e) {
            throw failure("transaction begin failed: " + e.getMessage(), e);
        }
        boolean ok = false;
        try {
            T result = work.get();
            conn.commit();
            ok = true;
            return result;
        } catch (SQLException e) {
            throw failure("transaction commit failed: " + e.getMessage(), e);
        } finally {
            try {
                if (!ok) conn.rollback();
            } catch (SQLException ignored) {
            }
            try {
                conn.setAutoCommit(true);
            } catch (SQLException ignored) {
            }
        }
    }

    public String dbPath() {
        return dbPath;
    }

    private void createSchema() throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE IF NOT EXISTS graph_roots (
                      id TEXT PRIMARY KEY,
                      origin TEXT NOT NULL UNIQUE,
                      scheme TEXT, host TEXT, port INTEGER,
                      created_at TEXT, updated_at TEXT
                    )""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS graph_nodes (
                      id INTEGER PRIMARY KEY AUTOINCREMENT,
                      root_id TEXT NOT NULL,
                      type TEXT NOT NULL,
                      name TEXT NOT NULL,
                      canonical_key TEXT NOT NULL,
                      properties TEXT,
                      status TEXT NOT NULL,
                      confidence REAL NOT NULL DEFAULT 1.0,
                      source_type TEXT,
                      source_id TEXT,
                      created_at TEXT, updated_at TEXT,
                      UNIQUE(root_id, type, canonical_key)
                    )""");
            st.execute("CREATE INDEX IF NOT EXISTS idx_nodes_root ON graph_nodes(root_id, type)");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS graph_edges (
                      id INTEGER PRIMARY KEY AUTOINCREMENT,
                      root_id TEXT NOT NULL,
                      source_node_id INTEGER NOT NULL,
                      target_node_id INTEGER NOT NULL,
                      relation_type TEXT NOT NULL,
                      status TEXT NOT NULL,
                      confidence REAL NOT NULL DEFAULT 1.0,
                      source_type TEXT,
                      source_id TEXT,
                      properties TEXT,
                      created_at TEXT, updated_at TEXT,
                      UNIQUE(root_id, source_node_id, target_node_id, relation_type)
                    )""");
            st.execute("CREATE INDEX IF NOT EXISTS idx_edges_src ON graph_edges(source_node_id)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_edges_dst ON graph_edges(target_node_id)");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS graph_evidence (
                      id INTEGER PRIMARY KEY AUTOINCREMENT,
                      root_id TEXT NOT NULL,
                      node_id INTEGER,
                      source_type TEXT,
                      source_id TEXT,
                      summary TEXT,
                      metadata TEXT,
                      created_at TEXT
                    )""");
            st.execute("CREATE INDEX IF NOT EXISTS idx_evidence_node ON graph_evidence(node_id, source_type)");
        }
        // 证据去重后用 hits 计数（旧库补列；列已存在时 SQLite 报 duplicate column，忽略）
        boolean hasHits = false;
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(graph_evidence)")) {
            while (rs.next()) {
                if ("hits".equalsIgnoreCase(rs.getString("name"))) hasHits = true;
            }
        }
        if (!hasHits) {
            try (Statement st = conn.createStatement()) {
                st.execute("ALTER TABLE graph_evidence ADD COLUMN hits INTEGER NOT NULL DEFAULT 1");
            }
        }
    }

    private static String now() {
        return LocalDateTime.now().format(TS);
    }

    private static String json(Object o) {
        return GSON.toJson(o == null ? new LinkedHashMap<>() : o);
    }

    private static Map<String, Object> fromJson(String s) {
        if (s == null || s.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            return GSON.fromJson(s, new com.google.gson.reflect.TypeToken<LinkedHashMap<String, Object>>() {}.getType());
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    // ============ ROOT ============

    /** 确保目标 Origin 存在，返回其 id（= origin）。 */
    public synchronized String ensureRoot(String origin, String scheme, String host, int port) {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO graph_roots(id, origin, scheme, host, port, created_at, updated_at) VALUES(?,?,?,?,?,?,?) "
                        + "ON CONFLICT(origin) DO UPDATE SET updated_at=excluded.updated_at")) {
            String t = now();
            ps.setString(1, origin);
            ps.setString(2, origin);
            ps.setString(3, scheme);
            ps.setString(4, host == null ? null : host.toLowerCase(java.util.Locale.ROOT));
            ps.setInt(5, port);
            ps.setString(6, t);
            ps.setString(7, t);
            ps.executeUpdate();
            return origin;
        } catch (SQLException e) {
            throw failure("ensureRoot failed: " + e.getMessage(), e);
        }
    }

    public synchronized List<String> listRoots() {
        List<String> out = new ArrayList<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT origin FROM graph_roots ORDER BY created_at DESC LIMIT 200")) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        } catch (SQLException e) {
            throw failure("listRoots failed: " + e.getMessage(), e);
        }
        return out;
    }

    /** root 是否已建档（graph_roots 有行）。 */
    public synchronized boolean rootExists(String origin) {
        if (origin == null) return false;
        try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM graph_roots WHERE origin=?")) {
            ps.setString(1, origin);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw failure("rootExists failed: " + e.getMessage(), e);
        }
    }

    /** 按 host（小写）与可选端口找已建档的 root，https:443 优先，其次 http:80，再按建档时间。 */
    public synchronized List<String> rootsForHost(String host, Integer port) {
        List<String> out = new ArrayList<>();
        if (host == null || host.isBlank()) return out;
        String sql = "SELECT origin FROM graph_roots WHERE lower(host)=?" + (port != null ? " AND port=?" : "")
                + " ORDER BY CASE WHEN scheme='https' AND port=443 THEN 0"
                + " WHEN scheme='http' AND port=80 THEN 1 ELSE 2 END, created_at ASC";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, host.toLowerCase(java.util.Locale.ROOT));
            if (port != null) ps.setInt(2, port);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getString(1));
            }
        } catch (SQLException e) {
            throw failure("rootsForHost failed: " + e.getMessage(), e);
        }
        return out;
    }

    // ============ NODE ============

    /**
     * 按 canonical key upsert 节点：已有则按事实等级推进状态（OBSERVED/DEVIVED/…），
     * 不产生重复节点。
     */
    public synchronized Node upsertNode(String rootId, NodeType type, String name, String canonicalKey,
                                        FactStatus status, double confidence,
                                        String sourceType, String sourceId, Map<String, Object> props) {
        String t = now();
        String sql = """
                INSERT INTO graph_nodes(root_id, type, name, canonical_key, properties, status, confidence, source_type, source_id, created_at, updated_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT(root_id, type, canonical_key) DO UPDATE SET
                  status=CASE
                    WHEN substr(status,1,1)='R' AND excluded.status IN ('OBSERVED','CONFIRMED') THEN excluded.status
                    WHEN (SELECT CASE
                            WHEN graph_nodes.type IN ('INTERFACE') AND excluded.status='OBSERVED' AND graph_nodes.status='INFERRED' THEN 1
                            WHEN graph_nodes.status='OBSERVED' THEN 0
                            WHEN excluded.status IN ('OBSERVED','CONFIRMED','DERIVED') AND graph_nodes.status IN ('INFERRED','DERIVED') THEN 1
                            WHEN excluded.status = graph_nodes.status THEN 1 ELSE 0 END
                         ) = 1 THEN excluded.status
                    ELSE graph_nodes.status END,
                  confidence=CASE WHEN excluded.confidence > graph_nodes.confidence THEN excluded.confidence ELSE graph_nodes.confidence END,
                  updated_at=excluded.updated_at
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, rootId);
            ps.setString(2, type.name());
            ps.setString(3, name);
            ps.setString(4, canonicalKey);
            ps.setString(5, json(props));
            ps.setString(6, status.name());
            ps.setDouble(7, confidence);
            ps.setString(8, sourceType);
            ps.setString(9, sourceId);
            ps.setString(10, t);
            ps.setString(11, t);
            ps.executeUpdate();
            // SQLite 对 ON CONFLICT DO UPDATE 不会产生新 rowid，getGeneratedKeys()
            // 返回的是连接上「上一次 INSERT」的 rowid——跨 root 时会拿到别的节点 id，
            // 造成边连到错误节点甚至自环。这里一律按自然键回查真实 id。
            Node resolved = getNodeByCanonical(rootId, type, canonicalKey);
            if (resolved != null) {
                return resolved;
            }
            long id;
            try (ResultSet keys = ps.getGeneratedKeys()) {
                id = keys.next() ? keys.getLong(1) : -1;
            }
            return id > 0 ? getNode(id) : null;
        } catch (SQLException e) {
            throw failure("upsertNode failed: " + e.getMessage(), e);
        }
    }

    public synchronized Node getNode(long id) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM graph_nodes WHERE id=?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? readNode(rs) : null;
            }
        } catch (SQLException e) {
            throw failure("getNode failed: " + e.getMessage(), e);
        }
    }

    public synchronized Node getNodeByCanonical(String rootId, NodeType type, String canonicalKey) {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT * FROM graph_nodes WHERE root_id=? AND type=? AND canonical_key=?")) {
            ps.setString(1, rootId);
            ps.setString(2, type.name());
            ps.setString(3, canonicalKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? readNode(rs) : null;
            }
        } catch (SQLException e) {
            throw failure("getNodeByCanonical failed: " + e.getMessage(), e);
        }
    }

    public synchronized List<Node> findNodes(String rootId, NodeType type, String keyword, int limit) {
        List<Node> out = new ArrayList<>();
        // limit<=0 表示不限量。不能把 0 直接拼进 LIMIT：SQLite 的 LIMIT 0 返回空集，
        // 会让 findInterfaces 的 module/entity 过滤分支永远“未找到匹配接口”。
        boolean limited = limit > 0;
        String sql = "SELECT * FROM graph_nodes WHERE root_id=?" + (type != null ? " AND type=?" : "")
                + (keyword != null && !keyword.isBlank() ? " AND (name LIKE ? OR canonical_key LIKE ?)" : "")
                + " ORDER BY id DESC" + (limited ? " LIMIT ?" : "");
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int i = 1;
            ps.setString(i++, rootId);
            if (type != null) {
                ps.setString(i++, type.name());
            }
            if (keyword != null && !keyword.isBlank()) {
                String like = "%" + keyword.trim() + "%";
                ps.setString(i++, like);
                ps.setString(i++, like);
            }
            if (limited) {
                ps.setInt(i, limit);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(readNode(rs));
                }
            }
        } catch (SQLException e) {
            throw failure("findNodes failed: " + e.getMessage(), e);
        }
        return out;
    }

    /**
     * 列出某 root 的节点（带上限），供图谱可视化等结构化读取使用。NOTE 不参与画布。
     *
     * <p>超出上限时优先保留：全部 ORIGIN（包含树的根）→ 最新的非 PARAMETER/EVIDENCE 节点 →
     * 最新的 PARAMETER/EVIDENCE。旧实现 {@code ORDER BY id ASC} 让大站点最新观测到的资产永远看不见。
     * 返回结果按 id 升序，保持视图的稳定顺序。
     */
    public synchronized List<Node> listNodes(String rootId, int limit) {
        int cap = limit > 0 ? limit : 500;
        Map<Long, Node> picked = new LinkedHashMap<>();
        String[] tiers = {
                "type='ORIGIN'",
                "type NOT IN ('NOTE','ORIGIN','PARAMETER','EVIDENCE')",
                "type IN ('PARAMETER','EVIDENCE')"
        };
        try {
            for (String tier : tiers) {
                int remaining = cap - picked.size();
                if (remaining <= 0) break;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT * FROM graph_nodes WHERE root_id=? AND " + tier + " ORDER BY id DESC LIMIT ?")) {
                    ps.setString(1, rootId);
                    ps.setInt(2, remaining);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            Node n = readNode(rs);
                            picked.put(n.id(), n);
                        }
                    }
                }
            }
        } catch (SQLException e) {
            throw failure("listNodes failed: " + e.getMessage(), e);
        }
        List<Node> out = new ArrayList<>(picked.values());
        out.sort(java.util.Comparator.comparingLong(Node::id));
        return out;
    }

    /** 列出某 root 的全部边（带上限）；与 NOTE 相连的边不计入画布预算。 */
    public synchronized List<Edge> listEdges(String rootId, int limit) {
        List<Edge> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT e.* FROM graph_edges e
                WHERE e.root_id=? AND NOT EXISTS (
                  SELECT 1 FROM graph_nodes n
                  WHERE n.root_id = e.root_id AND n.type='NOTE'
                    AND n.id IN (e.source_node_id, e.target_node_id))
                ORDER BY e.id DESC LIMIT ?""")) {
            ps.setString(1, rootId);
            ps.setInt(2, limit > 0 ? limit : 2000);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(readEdge(rs));
                }
            }
        } catch (SQLException e) {
            throw failure("listEdges failed: " + e.getMessage(), e);
        }
        // 超限时保留最新的边（与 listNodes 一致），结果仍按 id 升序
        out.sort(java.util.Comparator.comparingLong(Edge::id));
        return out;
    }

    /** 合并节点属性（不会删除已有键），用于补充指纹分类、页面标题等可增量信息。 */
    public synchronized void mergeNodeProperties(String rootId, NodeType type, String canonicalKey,
                                                  Map<String, Object> updates) {
        if (updates == null || updates.isEmpty()) return;
        Node existing = getNodeByCanonical(rootId, type, canonicalKey);
        if (existing == null) return;
        Map<String, Object> merged = new LinkedHashMap<>(existing.properties());
        merged.putAll(updates);
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE graph_nodes SET properties=?, updated_at=? WHERE id=?")) {
            ps.setString(1, json(merged));
            ps.setString(2, now());
            ps.setLong(3, existing.id());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw failure("mergeNodeProperties failed: " + e.getMessage(), e);
        }
    }

    /** 显式设置节点状态（确认/推翻假设）。 */
    public synchronized void setNodeStatus(long nodeId, FactStatus status, double confidence) {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE graph_nodes SET status=?, confidence=?, updated_at=? WHERE id=?")) {
            ps.setString(1, status.name());
            ps.setDouble(2, confidence);
            ps.setString(3, now());
            ps.setLong(4, nodeId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw failure("setNodeStatus failed: " + e.getMessage(), e);
        }
    }

    /** 按节点 id 合并属性（upsertNode 的冲突分支不会更新 properties，编辑必须走这里）。 */
    public synchronized void mergeNodePropertiesById(long nodeId, Map<String, Object> updates) {
        updateNodeNameAndProps(nodeId, null, updates);
    }

    /** 同时更新节点名称与合并属性；name 为 null 时保持原名。 */
    public synchronized void updateNodeNameAndProps(long nodeId, String name,
                                                    Map<String, Object> updates) {
        Node existing = getNode(nodeId);
        if (existing == null) return;
        Map<String, Object> merged = new LinkedHashMap<>(existing.properties());
        if (updates != null) merged.putAll(updates);
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE graph_nodes SET name=?, properties=?, updated_at=? WHERE id=?")) {
            ps.setString(1, name != null && !name.isBlank() ? name : existing.name());
            ps.setString(2, json(merged));
            ps.setString(3, now());
            ps.setLong(4, nodeId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw failure("updateNodeNameAndProps failed: " + e.getMessage(), e);
        }
    }

    /**
     * 笔记编辑专用：合并属性的同时把 version 换成该 root 的下一个可用版本号，
     * 让增量读取方（since_version）能把编辑后的笔记当作“新条目”重新读到。
     */
    public synchronized void bumpNoteVersionAndUpdate(long nodeId, String name,
                                                      Map<String, Object> updates) {
        Node existing = getNode(nodeId);
        if (existing == null) return;
        int next = 1;
        for (Node n : findNodes(existing.rootId(), NodeType.NOTE, null, 0)) {
            next = Math.max(next, noteVersion(n) + 1);
        }
        Map<String, Object> merged = new LinkedHashMap<>(existing.properties());
        if (updates != null) merged.putAll(updates);
        merged.put("version", next);
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE graph_nodes SET name=?, properties=?, updated_at=? WHERE id=?")) {
            ps.setString(1, name != null && !name.isBlank() ? name : existing.name());
            ps.setString(2, json(merged));
            ps.setString(3, now());
            ps.setLong(4, nodeId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw failure("bumpNoteVersionAndUpdate failed: " + e.getMessage(), e);
        }
    }

    /** 删除节点及其全部边与证据（人工删除笔记/节点用）。 */
    public synchronized void deleteNode(long nodeId) {
        try {
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM graph_edges WHERE source_node_id=? OR target_node_id=?")) {
                ps.setLong(1, nodeId);
                ps.setLong(2, nodeId);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM graph_evidence WHERE node_id=?")) {
                ps.setLong(1, nodeId);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM graph_nodes WHERE id=?")) {
                ps.setLong(1, nodeId);
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            throw failure("deleteNode failed: " + e.getMessage(), e);
        }
    }

    /**
     * 删除某个 root 的全部图谱数据：证据、边、节点与 root 行，返回删除的节点数。
     *
     * <p>用子查询同时清掉跨 root 脏边/脏证据（历史坏 id 可能让端点挂到别的 root）；
     * 事务由调用方（{@link GraphStore#write}）或本方法外层统一提供。
     */
    public synchronized int deleteRoot(String rootId) {
        if (rootId == null || rootId.isBlank()) return 0;
        String nodeSub = "SELECT id FROM graph_nodes WHERE root_id=?";
        try {
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM graph_evidence WHERE root_id=? OR node_id IN (" + nodeSub + ")")) {
                ps.setString(1, rootId);
                ps.setString(2, rootId);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM graph_edges WHERE root_id=? OR source_node_id IN (" + nodeSub
                            + ") OR target_node_id IN (" + nodeSub + ")")) {
                ps.setString(1, rootId);
                ps.setString(2, rootId);
                ps.setString(3, rootId);
                ps.executeUpdate();
            }
            int nodes;
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM graph_nodes WHERE root_id=?")) {
                ps.setString(1, rootId);
                nodes = ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM graph_roots WHERE id=? OR origin=?")) {
                ps.setString(1, rootId);
                ps.setString(2, rootId);
                ps.executeUpdate();
            }
            return nodes;
        } catch (SQLException e) {
            throw failure("deleteRoot failed: " + e.getMessage(), e);
        }
    }

    /** 一次笔记写入的结果。duplicate=true 表示同目标下已有等价正文，未新建。 */
    public record NoteInsert(Node node, int version, boolean duplicate) {
    }

    /**
     * 原子写入一条 NOTE：版本号分配、去重、节点与挂载边在同一把锁内完成，
     * 避免两个 Agent 并发拿到同一个版本号。
     *
     * @param forcedVersion 导入历史笔记时保留原版本号；为 null 时按站点内递增分配
     */
    public synchronized NoteInsert upsertNote(String rootId, Long targetNodeId, String content,
                                              String kind, String author, String sourceType,
                                              String sourceId, Integer forcedVersion) {
        String text = content == null ? "" : content.trim();
        String normalized = text.replaceAll("\\s+", " ").toLowerCase(java.util.Locale.ROOT);
        Long target = targetNodeId != null && targetNodeId > 0 ? targetNodeId : null;

        int maxVersion = 0;
        for (Node n : findNodes(rootId, NodeType.NOTE, null, 0)) {
            int v = noteVersion(n);
            if (v > maxVersion) maxVersion = v;
            Long existingTarget = propLong(n.prop("target"));
            boolean sameTarget = (existingTarget == null ? 0L : existingTarget)
                    == (target == null ? 0L : target);
            String existing = String.valueOf(n.prop("content"))
                    .replaceAll("\\s+", " ").toLowerCase(java.util.Locale.ROOT);
            if (sameTarget && !normalized.isEmpty() && normalized.equals(existing)) {
                return new NoteInsert(n, v, true);
            }
        }
        int version = forcedVersion != null && forcedVersion > 0 ? forcedVersion : maxVersion + 1;
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("content", text);
        props.put("kind", kind == null || kind.isBlank() ? "note" : kind.trim().toLowerCase(java.util.Locale.ROOT));
        props.put("version", version);
        props.put("author", author == null ? "" : author);
        props.put("target", target == null ? 0 : target);
        props.put("edited_at", now());
        String key = forcedVersion != null
                ? rootId + "|note:import:" + sha1(normalized + "|" + version)
                : rootId + "|note:" + java.util.UUID.randomUUID();
        Node node = upsertNode(rootId, NodeType.NOTE, noteTitle(text), key,
                FactStatus.INFERRED, 1.0, sourceType, sourceId, props);
        if (target != null) {
            upsertEdge(rootId, node.id(), target, EdgeType.RELATED_TO,
                    FactStatus.INFERRED, 1.0, sourceType, sourceId, Map.of("kind", "note"));
        } else {
            Node origin = getNodeByCanonical(rootId, NodeType.ORIGIN, rootId);
            if (origin != null) {
                upsertEdge(rootId, origin.id(), node.id(), EdgeType.RELATED_TO,
                        FactStatus.INFERRED, 1.0, sourceType, sourceId, Map.of("kind", "note"));
            }
        }
        return new NoteInsert(node, version, false);
    }

    /** NOTE 节点的版本号（Gson 反序列化后数字是 Double，需要按 Number 读取）。 */
    public static int noteVersion(Node node) {
        Object v = node == null ? null : node.prop("version");
        return v instanceof Number n ? (int) n.doubleValue() : 0;
    }

    private static Long propLong(Object v) {
        return v instanceof Number n ? (long) n.doubleValue() : null;
    }

    /** 笔记标题：正文首个非空行，截断 60 字。 */
    public static String noteTitle(String content) {
        String text = content == null ? "" : content.trim();
        int nl = text.indexOf('\n');
        String first = (nl >= 0 ? text.substring(0, nl) : text).trim();
        if (first.isEmpty()) first = text.replaceAll("\\s+", " ").trim();
        if (first.isEmpty()) first = "（空笔记）";
        return first.length() <= 60 ? first : first.substring(0, 59) + "…";
    }

    private static String sha1(String s) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    // ============ EDGE ============

    /**
     * 边 upsert。状态合并规则：显式裁决（CONFIRMED / REJECTED）只能被相反的显式裁决改写——
     * 弱于它的再次断言（INFERRED/DERIVED/OBSERVED）保持原状态；其余取较强者
     * （OBSERVED > DERIVED > INFERRED）。旧实现会把 CONFIRMED 降成 INFERRED/OBSERVED。
     */
    public synchronized Edge upsertEdge(String rootId, long sourceNodeId, long targetNodeId, EdgeType relation,
                                        FactStatus status, double confidence,
                                        String sourceType, String sourceId, Map<String, Object> props) {
        String t = now();
        String sql = """
                INSERT INTO graph_edges(root_id, source_node_id, target_node_id, relation_type, status, confidence, source_type, source_id, properties, created_at, updated_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT(root_id, source_node_id, target_node_id, relation_type) DO UPDATE SET
                  status=CASE
                    WHEN graph_edges.status='REJECTED' THEN
                      CASE WHEN excluded.status='CONFIRMED' THEN 'CONFIRMED' ELSE 'REJECTED' END
                    WHEN graph_edges.status='CONFIRMED' THEN 'CONFIRMED'
                    WHEN excluded.status IN ('CONFIRMED','REJECTED') THEN excluded.status
                    WHEN graph_edges.status='OBSERVED' OR excluded.status='OBSERVED' THEN 'OBSERVED'
                    WHEN graph_edges.status='DERIVED' OR excluded.status='DERIVED' THEN 'DERIVED'
                    ELSE excluded.status END,
                  confidence=CASE WHEN excluded.confidence > graph_edges.confidence THEN excluded.confidence ELSE graph_edges.confidence END,
                  updated_at=excluded.updated_at
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, rootId);
            ps.setLong(2, sourceNodeId);
            ps.setLong(3, targetNodeId);
            ps.setString(4, relation.name());
            ps.setString(5, status.name());
            ps.setDouble(6, confidence);
            ps.setString(7, sourceType);
            ps.setString(8, sourceId);
            ps.setString(9, json(props));
            ps.setString(10, t);
            ps.setString(11, t);
            ps.executeUpdate();
            // 同 upsertNode：冲突更新后不能用 getGeneratedKeys() 的 rowid
            Edge resolved = getEdge(rootId, sourceNodeId, targetNodeId, relation);
            if (resolved != null) {
                return resolved;
            }
            long id;
            try (ResultSet keys = ps.getGeneratedKeys()) {
                id = keys.next() ? keys.getLong(1) : -1;
            }
            return id > 0 ? getEdge(id) : null;
        } catch (SQLException e) {
            throw failure("upsertEdge failed: " + e.getMessage(), e);
        }
    }

    public synchronized Edge getEdge(long id) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM graph_edges WHERE id=?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? readEdge(rs) : null;
            }
        } catch (SQLException e) {
            throw failure("getEdge failed: " + e.getMessage(), e);
        }
    }

    private synchronized Edge getEdge(String rootId, long src, long dst, EdgeType type) {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT * FROM graph_edges WHERE root_id=? AND source_node_id=? AND target_node_id=? AND relation_type=?")) {
            ps.setString(1, rootId);
            ps.setLong(2, src);
            ps.setLong(3, dst);
            ps.setString(4, type.name());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? readEdge(rs) : null;
            }
        } catch (SQLException e) {
            throw failure("getEdge failed: " + e.getMessage(), e);
        }
    }

    public synchronized void setEdgeStatus(long edgeId, FactStatus status, double confidence) {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE graph_edges SET status=?, confidence=?, updated_at=? WHERE id=?")) {
            ps.setString(1, status.name());
            ps.setDouble(2, confidence);
            ps.setString(3, now());
            ps.setLong(4, edgeId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw failure("setEdgeStatus failed: " + e.getMessage(), e);
        }
    }

    // ============ NEIGHBORS / SUBGRAPH ============

    /** 邻接对：一条边 + 对端节点。 */
    public record Junction(Edge edge, Node node) {
    }

    /** 邻接（双向）：返回 (边, 对端节点) 列表，可按关系类型过滤。 */
    public synchronized List<Junction> neighbors(long nodeId, Set<EdgeType> relationTypes, int cap) {
        List<Junction> out = new ArrayList<>();
        boolean filtered = relationTypes != null && !relationTypes.isEmpty();
        String typeFilter = filtered
                ? " AND e.relation_type IN (" + placeholders(relationTypes.size()) + ")" : "";
        String cols = """
                SELECT e.*, n.id AS nid, n.root_id AS nroot, n.type AS ntype, n.name AS nname,
                       n.canonical_key AS nkey, n.properties AS nprops, n.status AS nstatus,
                       n.confidence AS nconf, n.source_type AS nsrc, n.source_id AS nsrcid,
                       n.created_at AS nc, n.updated_at AS nu
                """;
        // 两个半边各自命中 idx_edges_src / idx_edges_dst；旧实现的 JOIN ON CASE 会全表扫描所有 root 的边。
        // 推翻（REJECTED）的边与节点都不再作为邻接返回。
        String sql = cols + """
                FROM graph_edges e JOIN graph_nodes n ON n.id = e.target_node_id
                WHERE e.source_node_id=? AND e.status != 'REJECTED' AND n.status != 'REJECTED'""" + typeFilter
                + " UNION ALL " + cols + """
                FROM graph_edges e JOIN graph_nodes n ON n.id = e.source_node_id
                WHERE e.target_node_id=? AND e.source_node_id != e.target_node_id
                  AND e.status != 'REJECTED' AND n.status != 'REJECTED'""" + typeFilter
                + " LIMIT ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int i = 1;
            for (int half = 0; half < 2; half++) {
                ps.setLong(i++, nodeId);
                if (filtered) {
                    for (EdgeType t : relationTypes) {
                        ps.setString(i++, t.name());
                    }
                }
            }
            ps.setInt(i, cap);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Edge e = readEdge(rs);
                    Node n = readNodeFrom(rs);
                    out.add(new Junction(e, n));
                }
            }
        } catch (SQLException e) {
            throw failure("neighbors failed: " + e.getMessage(), e);
        }
        return out;
    }

    private static String placeholders(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(',');
            sb.append('?');
        }
        return sb.toString();
    }

    // ============ EVIDENCE ============

    public synchronized Evidence addEvidence(String rootId, Long nodeId, String sourceType,
                                             String sourceId, String summary, Map<String, Object> metadata) {
        String t = now();
        // 去重：同一 (root, node, source_type, summary) 只保留一行，重复观测只累加 hits
        try (PreparedStatement find = conn.prepareStatement(
                "SELECT * FROM graph_evidence WHERE node_id IS ? AND source_type IS ? AND summary IS ? AND root_id=? "
                        + "ORDER BY id DESC LIMIT 1")) {
            if (nodeId != null) {
                find.setLong(1, nodeId);
            } else {
                find.setNull(1, java.sql.Types.INTEGER);
            }
            find.setString(2, sourceType);
            find.setString(3, summary);
            find.setString(4, rootId);
            try (ResultSet rs = find.executeQuery()) {
                if (rs.next()) {
                    long id = rs.getLong("id");
                    Evidence existing = new Evidence(id, rs.getString("root_id"), nodeId,
                            rs.getString("source_type"), rs.getString("source_id"), rs.getString("summary"),
                            fromJson(rs.getString("metadata")), rs.getString("created_at"));
                    try (PreparedStatement up = conn.prepareStatement(
                            "UPDATE graph_evidence SET hits=hits+1 WHERE id=?")) {
                        up.setLong(1, id);
                        up.executeUpdate();
                    }
                    return existing;
                }
            }
        } catch (SQLException e) {
            throw failure("addEvidence failed: " + e.getMessage(), e);
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO graph_evidence(root_id, node_id, source_type, source_id, summary, metadata, created_at) VALUES(?,?,?,?,?,?,?)",
                Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, rootId);
            if (nodeId != null) {
                ps.setLong(2, nodeId);
            } else {
                ps.setNull(2, java.sql.Types.INTEGER);
            }
            ps.setString(3, sourceType);
            ps.setString(4, sourceId);
            ps.setString(5, summary);
            ps.setString(6, json(metadata));
            ps.setString(7, t);
            ps.executeUpdate();
            long id;
            try (ResultSet keys = ps.getGeneratedKeys()) {
                id = keys.next() ? keys.getLong(1) : -1;
            }
            return new Evidence(id, rootId, nodeId, sourceType, sourceId, summary, metadata != null ? metadata : new LinkedHashMap<>(), t);
        } catch (SQLException e) {
            throw failure("addEvidence failed: " + e.getMessage(), e);
        }
    }

    public synchronized List<Evidence> evidenceFor(Long nodeId, int limit) {
        List<Evidence> out = new ArrayList<>();
        String sql = "SELECT * FROM graph_evidence WHERE " + (nodeId != null ? "node_id=?" : "1=1") + " ORDER BY id DESC LIMIT ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int i = 1;
            if (nodeId != null) {
                ps.setLong(i++, nodeId);
            }
            ps.setInt(i, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Object nodeIdObj = rs.getObject("node_id");
                    Long rowNodeId = nodeIdObj == null ? null : ((Number) nodeIdObj).longValue();
                    out.add(new Evidence(rs.getLong("id"), rs.getString("root_id"),
                            rowNodeId, rs.getString("source_type"),
                            rs.getString("source_id"), rs.getString("summary"),
                            fromJson(rs.getString("metadata")), rs.getString("created_at")));
                }
            }
        } catch (SQLException e) {
            throw failure("evidenceFor failed: " + e.getMessage(), e);
        }
        return out;
    }

    // ============ 读取辅助 ============

    private static Node readNode(ResultSet rs) throws SQLException {
        return new Node(rs.getLong("id"), rs.getString("root_id"), NodeType.valueOf(rs.getString("type")),
                rs.getString("name"), rs.getString("canonical_key"),
                FactStatus.valueOf(rs.getString("status")), rs.getDouble("confidence"),
                rs.getString("source_type"), rs.getString("source_id"),
                fromJson(rs.getString("properties")), rs.getString("created_at"), rs.getString("updated_at"));
    }

    private static Node readNodeFrom(ResultSet rs) throws SQLException {
        return new Node(rs.getLong("nid"), rs.getString("nroot"), NodeType.valueOf(rs.getString("ntype")),
                rs.getString("nname"), rs.getString("nkey"),
                FactStatus.valueOf(rs.getString("nstatus")), rs.getDouble("nconf"),
                rs.getString("nsrc"), rs.getString("nsrcid"),
                fromJson(rs.getString("nprops")), rs.getString("nc"), rs.getString("nu"));
    }

    private static Edge readEdge(ResultSet rs) throws SQLException {
        return new Edge(rs.getLong("id"), rs.getString("root_id"),
                rs.getLong("source_node_id"), rs.getLong("target_node_id"),
                EdgeType.valueOf(rs.getString("relation_type")),
                FactStatus.valueOf(rs.getString("status")), rs.getDouble("confidence"),
                rs.getString("source_type"), rs.getString("source_id"),
                fromJson(rs.getString("properties")), rs.getString("created_at"), rs.getString("updated_at"));
    }

    /** SQL 失败转运行时异常；连接已被关闭（项目关闭与操作竞态）时给出明确的 {@link GraphClosedException}。 */
    private RuntimeException failure(String message, SQLException e) {
        boolean connClosed;
        try {
            connClosed = conn.isClosed();
        } catch (SQLException ignored) {
            connClosed = true;
        }
        if (connClosed) {
            return new GraphClosedException(GraphStore.CLOSED_MESSAGE);
        }
        return new IllegalStateException(message, e);
    }

    @Override
    public synchronized void close() throws SQLException {
        conn.close();
    }
}