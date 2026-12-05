import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.concurrent.Executors;

public class PatientService {

    static final String DB_HOST = env("DB_HOST", "db");
    static final String DB_PORT = env("DB_PORT", "5432");
    static final String DB_NAME = env("DB_NAME", "patient_db");
    static final String DB_USER = env("DB_USER", "postgres");
    static final String DB_PASS = env("DB_PASS", "clinic");
    static final int PORT = 8081;

    static String env(String key, String def) {
        String value = System.getenv(key);
        return value == null || value.isEmpty() ? def : value;
    }

    public static void main(String[] args) throws Exception {
        waitForDb();
        createTable();

        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.createContext("/health", ex -> reply(ex, 200, "{\"status\":\"ok\",\"service\":\"patient-service\"}"));
        server.createContext("/patients", PatientService::handle);
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.start();

        System.out.println("patient-service started on " + PORT);
    }

    static Connection db() throws SQLException {
        String url = "jdbc:postgresql://" + DB_HOST + ":" + DB_PORT + "/" + DB_NAME;
        return DriverManager.getConnection(url, DB_USER, DB_PASS);
    }

    static void waitForDb() throws InterruptedException {
        for (int i = 1; i <= 30; i++) {
            try (Connection c = db()) {
                System.out.println("database is ready");
                return;
            } catch (SQLException e) {
                System.out.println("waiting for database, attempt " + i);
                Thread.sleep(2000);
            }
        }
        throw new IllegalStateException("database is not available");
    }

    static void createTable() throws SQLException {
        String sql = "CREATE TABLE IF NOT EXISTS patients ("
                + "id SERIAL PRIMARY KEY,"
                + "full_name TEXT NOT NULL,"
                + "phone TEXT NOT NULL,"
                + "birth_date DATE,"
                + "policy TEXT,"
                + "created_at TIMESTAMP NOT NULL DEFAULT now())";
        try (Connection c = db(); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    static void handle(HttpExchange ex) throws IOException {
        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getPath();
        try {
            if (path.equals("/patients") || path.equals("/patients/")) {
                switch (method) {
                    case "GET" -> reply(ex, 200, list().toString());
                    case "POST" -> reply(ex, 201, create(readBody(ex)).toString());
                    default -> reply(ex, 405, err("method not allowed"));
                }
                return;
            }

            int id = parseId(path);
            if (id < 0) {
                reply(ex, 404, err("wrong id"));
                return;
            }

            switch (method) {
                case "GET" -> {
                    JSONObject patient = find(id);
                    if (patient == null) {
                        reply(ex, 404, err("patient not found"));
                    } else {
                        reply(ex, 200, patient.toString());
                    }
                }
                case "PUT" -> {
                    JSONObject patient = update(id, readBody(ex));
                    if (patient == null) {
                        reply(ex, 404, err("patient not found"));
                    } else {
                        reply(ex, 200, patient.toString());
                    }
                }
                case "DELETE" -> {
                    if (remove(id)) {
                        reply(ex, 204, null);
                    } else {
                        reply(ex, 404, err("patient not found"));
                    }
                }
                default -> reply(ex, 405, err("method not allowed"));
            }
        } catch (IllegalArgumentException e) {
            reply(ex, 400, err(e.getMessage()));
        } catch (Exception e) {
            e.printStackTrace();
            reply(ex, 500, err("internal error"));
        }
    }

    static JSONArray list() throws SQLException {
        JSONArray result = new JSONArray();
        String sql = "SELECT id, full_name, phone, birth_date, policy FROM patients ORDER BY id";
        try (Connection c = db();
             PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                result.put(toJson(rs));
            }
        }
        return result;
    }

    static JSONObject find(int id) throws SQLException {
        String sql = "SELECT id, full_name, phone, birth_date, policy FROM patients WHERE id = ?";
        try (Connection c = db(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? toJson(rs) : null;
            }
        }
    }

    static JSONObject create(JSONObject body) throws SQLException {
        String name = body.optString("full_name", "").trim();
        String phone = body.optString("phone", "").trim();
        if (name.isEmpty() || phone.isEmpty()) {
            throw new IllegalArgumentException("full_name and phone are required");
        }
        String birth = body.optString("birth_date", "").trim();
        String policy = body.optString("policy", "").trim();

        String sql = "INSERT INTO patients (full_name, phone, birth_date, policy) "
                + "VALUES (?, ?, ?::date, ?) RETURNING id, full_name, phone, birth_date, policy";
        try (Connection c = db(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, name);
            ps.setString(2, phone);
            if (birth.isEmpty()) {
                ps.setNull(3, Types.VARCHAR);
            } else {
                ps.setString(3, birth);
            }
            ps.setString(4, policy);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return toJson(rs);
            }
        }
    }

    static JSONObject update(int id, JSONObject body) throws SQLException {
        String name = body.optString("full_name", "").trim();
        String phone = body.optString("phone", "").trim();
        if (name.isEmpty() || phone.isEmpty()) {
            throw new IllegalArgumentException("full_name and phone are required");
        }
        String birth = body.optString("birth_date", "").trim();
        String policy = body.optString("policy", "").trim();

        String sql = "UPDATE patients SET full_name = ?, phone = ?, birth_date = ?::date, policy = ? "
                + "WHERE id = ? RETURNING id, full_name, phone, birth_date, policy";
        try (Connection c = db(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, name);
            ps.setString(2, phone);
            if (birth.isEmpty()) {
                ps.setNull(3, Types.VARCHAR);
            } else {
                ps.setString(3, birth);
            }
            ps.setString(4, policy);
            ps.setInt(5, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? toJson(rs) : null;
            }
        }
    }

    static boolean remove(int id) throws SQLException {
        String sql = "DELETE FROM patients WHERE id = ?";
        try (Connection c = db(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, id);
            return ps.executeUpdate() > 0;
        }
    }

    static JSONObject toJson(ResultSet rs) throws SQLException {
        Date birth = rs.getDate("birth_date");
        return new JSONObject()
                .put("id", rs.getInt("id"))
                .put("full_name", rs.getString("full_name"))
                .put("phone", rs.getString("phone"))
                .put("birth_date", birth == null ? JSONObject.NULL : birth.toString())
                .put("policy", rs.getString("policy"));
    }

    static int parseId(String path) {
        try {
            return Integer.parseInt(path.substring(path.lastIndexOf('/') + 1));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    static JSONObject readBody(HttpExchange ex) throws IOException {
        String raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).trim();
        if (raw.isEmpty()) {
            throw new IllegalArgumentException("json body is required");
        }
        return new JSONObject(raw);
    }

    static String err(String message) {
        return new JSONObject().put("message", message).toString();
    }

    static void reply(HttpExchange ex, int code, String body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        if (body == null || code == 204) {
            ex.sendResponseHeaders(code, -1);
        } else {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(code, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        }
        ex.close();
    }
}