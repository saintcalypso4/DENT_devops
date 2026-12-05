import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.Executors;

public class DoctorService {

    static final String DB_HOST = env("DB_HOST", "db");
    static final String DB_PORT = env("DB_PORT", "5432");
    static final String DB_NAME = env("DB_NAME", "doctor_db");
    static final String DB_USER = env("DB_USER", "postgres");
    static final String DB_PASS = env("DB_PASS", "clinic");
    static final int PORT = 8082;

    static String env(String key, String def) {
        String value = System.getenv(key);
        return value == null || value.isEmpty() ? def : value;
    }

    public static void main(String[] args) throws Exception {
        Repo.start();

        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.createContext("/health", ex -> send(ex, 200, "{\"status\":\"ok\",\"service\":\"doctor-service\"}"));
        server.createContext("/doctors", DoctorService::route);
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.start();

        System.out.println("doctor-service started on " + PORT);
    }

    static void route(HttpExchange ex) throws IOException {
        String[] parts = ex.getRequestURI().getPath().split("/");
        try {
            if (parts.length < 3) {
                switch (ex.getRequestMethod()) {
                    case "GET" -> send(ex, 200, Repo.all().toString());
                    case "POST" -> send(ex, 201, Repo.add(read(ex)).toString());
                    default -> send(ex, 405, fault("method not allowed"));
                }
                return;
            }

            int id = Integer.parseInt(parts[2]);

            if ("GET".equals(ex.getRequestMethod())) {
                JSONObject doctor = Repo.byId(id);
                if (doctor == null) {
                    send(ex, 404, fault("doctor not found"));
                } else {
                    send(ex, 200, doctor.toString());
                }
            } else if ("PUT".equals(ex.getRequestMethod())) {
                JSONObject doctor = Repo.save(id, read(ex));
                if (doctor == null) {
                    send(ex, 404, fault("doctor not found"));
                } else {
                    send(ex, 200, doctor.toString());
                }
            } else if ("DELETE".equals(ex.getRequestMethod())) {
                if (Repo.drop(id)) {
                    send(ex, 204, null);
                } else {
                    send(ex, 404, fault("doctor not found"));
                }
            } else {
                send(ex, 405, fault("method not allowed"));
            }
        } catch (NumberFormatException e) {
            send(ex, 404, fault("wrong id"));
        } catch (IllegalArgumentException e) {
            send(ex, 400, fault(e.getMessage()));
        } catch (SQLException e) {
            e.printStackTrace();
            send(ex, 500, fault("database error"));
        }
    }

    static JSONObject read(HttpExchange ex) throws IOException {
        String raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).trim();
        if (raw.isEmpty()) {
            throw new IllegalArgumentException("json body is required");
        }
        return new JSONObject(raw);
    }

    static String fault(String message) {
        return new JSONObject().put("message", message).toString();
    }

    static void send(HttpExchange ex, int code, String body) throws IOException {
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

    static class Repo {

        static Connection open() throws SQLException {
            String url = "jdbc:postgresql://" + DB_HOST + ":" + DB_PORT + "/" + DB_NAME;
            return DriverManager.getConnection(url, DB_USER, DB_PASS);
        }

        static void start() throws Exception {
            for (int attempt = 1; attempt <= 30; attempt++) {
                try (Connection c = open(); Statement st = c.createStatement()) {
                    st.execute("CREATE TABLE IF NOT EXISTS doctors ("
                            + "id SERIAL PRIMARY KEY,"
                            + "full_name TEXT NOT NULL,"
                            + "specialization TEXT NOT NULL,"
                            + "cabinet TEXT,"
                            + "work_hours TEXT,"
                            + "created_at TIMESTAMP NOT NULL DEFAULT now())");
                    System.out.println("doctors table is ready");
                    return;
                } catch (SQLException e) {
                    System.out.println("database is not ready, attempt " + attempt);
                    Thread.sleep(2000);
                }
            }
            throw new IllegalStateException("database is not available");
        }

        static JSONArray all() throws SQLException {
            JSONArray result = new JSONArray();
            String sql = "SELECT id, full_name, specialization, cabinet, work_hours FROM doctors ORDER BY id";
            try (Connection c = open();
                 PreparedStatement ps = c.prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.put(toJson(rs));
                }
            }
            return result;
        }

        static JSONObject byId(int id) throws SQLException {
            String sql = "SELECT id, full_name, specialization, cabinet, work_hours FROM doctors WHERE id = ?";
            try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setInt(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? toJson(rs) : null;
                }
            }
        }

        static JSONObject add(JSONObject body) throws SQLException {
            String name = body.optString("full_name", "").trim();
            String specialization = body.optString("specialization", "").trim();
            if (name.isEmpty() || specialization.isEmpty()) {
                throw new IllegalArgumentException("full_name and specialization are required");
            }
            String cabinet = body.optString("cabinet", "").trim();
            String hours = body.optString("work_hours", "").trim();

            String sql = "INSERT INTO doctors (full_name, specialization, cabinet, work_hours) "
                    + "VALUES (?, ?, ?, ?) RETURNING id, full_name, specialization, cabinet, work_hours";
            try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, name);
                ps.setString(2, specialization);
                ps.setString(3, cabinet);
                ps.setString(4, hours);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return toJson(rs);
                }
            }
        }

        static JSONObject save(int id, JSONObject body) throws SQLException {
            String name = body.optString("full_name", "").trim();
            String specialization = body.optString("specialization", "").trim();
            if (name.isEmpty() || specialization.isEmpty()) {
                throw new IllegalArgumentException("full_name and specialization are required");
            }
            String cabinet = body.optString("cabinet", "").trim();
            String hours = body.optString("work_hours", "").trim();

            String sql = "UPDATE doctors SET full_name = ?, specialization = ?, cabinet = ?, work_hours = ? "
                    + "WHERE id = ? RETURNING id, full_name, specialization, cabinet, work_hours";
            try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, name);
                ps.setString(2, specialization);
                ps.setString(3, cabinet);
                ps.setString(4, hours);
                ps.setInt(5, id);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? toJson(rs) : null;
                }
            }
        }

        static boolean drop(int id) throws SQLException {
            String sql = "DELETE FROM doctors WHERE id = ?";
            try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setInt(1, id);
                return ps.executeUpdate() > 0;
            }
        }

        static JSONObject toJson(ResultSet rs) throws SQLException {
            return new JSONObject()
                    .put("id", rs.getInt("id"))
                    .put("full_name", rs.getString("full_name"))
                    .put("specialization", rs.getString("specialization"))
                    .put("cabinet", rs.getString("cabinet"))
                    .put("work_hours", rs.getString("work_hours"));
        }
    }
}