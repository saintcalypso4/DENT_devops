import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.NoSuchElementException;
import java.util.concurrent.Executors;

public class AppointmentService {

    static final String DB_HOST = env("DB_HOST", "db");
    static final String DB_PORT = env("DB_PORT", "5432");
    static final String DB_NAME = env("DB_NAME", "appointment_db");
    static final String DB_USER = env("DB_USER", "postgres");
    static final String DB_PASS = env("DB_PASS", "clinic");

    static final String PATIENTS = env("PATIENT_URL", "http://patient-service:8081");
    static final String DOCTORS = env("DOCTOR_URL", "http://doctor-service:8082");

    static final int PORT = 8083;

    static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    static String env(String key, String def) {
        String value = System.getenv(key);
        return value == null || value.isEmpty() ? def : value;
    }

    public static void main(String[] args) throws Exception {
        Store.start();

        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.createContext("/health", ex -> send(ex, 200, "{\"status\":\"ok\",\"service\":\"appointment-service\"}"));
        server.createContext("/appointments", AppointmentService::route);
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.start();

        System.out.println("appointment-service started on " + PORT);
    }

    static void route(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        String method = ex.getRequestMethod();
        try {
            if (path.equals("/appointments") || path.equals("/appointments/")) {
                if (method.equals("GET")) {
                    send(ex, 200, Store.all().toString());
                } else if (method.equals("POST")) {
                    send(ex, 201, book(read(ex)).toString());
                } else {
                    send(ex, 405, fault("method not allowed"));
                }
                return;
            }

            int id = parseId(path);
            if (id < 0) {
                send(ex, 404, fault("wrong id"));
                return;
            }

            if (method.equals("GET")) {
                JSONObject appointment = Store.byId(id);
                if (appointment == null) {
                    send(ex, 404, fault("appointment not found"));
                    return;
                }
                appointment.put("patient", orNull(Upstream.get(PATIENTS + "/patients/" + appointment.getInt("patient_id"))));
                appointment.put("doctor", orNull(Upstream.get(DOCTORS + "/doctors/" + appointment.getInt("doctor_id"))));
                send(ex, 200, appointment.toString());
            } else if (method.equals("DELETE")) {
                if (Store.cancel(id)) {
                    send(ex, 204, null);
                } else {
                    send(ex, 404, fault("appointment not found"));
                }
            } else {
                send(ex, 405, fault("method not allowed"));
            }
        } catch (IllegalArgumentException e) {
            send(ex, 400, fault(e.getMessage()));
        } catch (NoSuchElementException e) {
            send(ex, 404, fault(e.getMessage()));
        } catch (IllegalStateException e) {
            send(ex, 409, fault(e.getMessage()));
        } catch (Exception e) {
            e.printStackTrace();
            send(ex, 500, fault("internal error"));
        }
    }

    static JSONObject book(JSONObject body) throws SQLException {
        int patientId = body.optInt("patient_id", 0);
        int doctorId = body.optInt("doctor_id", 0);
        String slot = body.optString("slot", "").trim();
        String procedure = body.optString("procedure", "").trim();
        double price = body.optDouble("price", 0);

        if (patientId <= 0 || doctorId <= 0) {
            throw new IllegalArgumentException("patient_id and doctor_id are required");
        }
        if (slot.isEmpty()) {
            throw new IllegalArgumentException("slot is required");
        }
        if (procedure.isEmpty()) {
            throw new IllegalArgumentException("procedure is required");
        }
        try {
            LocalDateTime.parse(slot);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("slot format is 2026-12-10T10:00");
        }

        if (Upstream.get(PATIENTS + "/patients/" + patientId) == null) {
            throw new NoSuchElementException("patient " + patientId + " not found");
        }
        if (Upstream.get(DOCTORS + "/doctors/" + doctorId) == null) {
            throw new NoSuchElementException("doctor " + doctorId + " not found");
        }

        return Store.insert(patientId, doctorId, slot, procedure, price);
    }

    static JSONObject read(HttpExchange ex) throws IOException {
        String raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).trim();
        if (raw.isEmpty()) {
            throw new IllegalArgumentException("json body is required");
        }
        return new JSONObject(raw);
    }

    static int parseId(String path) {
        try {
            return Integer.parseInt(path.substring(path.lastIndexOf('/') + 1));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    static Object orNull(JSONObject value) {
        return value == null ? JSONObject.NULL : value;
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

    static class Upstream {

        static JSONObject get(String url) {
            for (int attempt = 1; attempt <= 10; attempt++) {
                try {
                    HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                            .timeout(Duration.ofSeconds(5))
                            .GET()
                            .build();
                    HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

                    if (response.statusCode() == 404) {
                        return null;
                    }
                    if (response.statusCode() != 200) {
                        throw new IOException("unexpected status " + response.statusCode());
                    }
                    return new JSONObject(response.body());
                } catch (IOException | InterruptedException e) {
                    if (attempt == 10) {
                        throw new IllegalStateException("service is not available: " + url);
                    }
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
            return null;
        }
    }

    static class Store {

        static Connection open() throws SQLException {
            String url = "jdbc:postgresql://" + DB_HOST + ":" + DB_PORT + "/" + DB_NAME;
            return DriverManager.getConnection(url, DB_USER, DB_PASS);
        }

        static void start() throws Exception {
            for (int attempt = 1; attempt <= 30; attempt++) {
                try (Connection c = open(); Statement st = c.createStatement()) {
                    st.execute("CREATE TABLE IF NOT EXISTS appointments ("
                            + "id SERIAL PRIMARY KEY,"
                            + "patient_id INT NOT NULL,"
                            + "doctor_id INT NOT NULL,"
                            + "slot TIMESTAMP NOT NULL,"
                            + "procedure TEXT NOT NULL,"
                            + "price NUMERIC(10,2) NOT NULL DEFAULT 0,"
                            + "status TEXT NOT NULL DEFAULT 'booked',"
                            + "created_at TIMESTAMP NOT NULL DEFAULT now(),"
                            + "CONSTRAINT uq_doctor_slot UNIQUE (doctor_id, slot))");
                    System.out.println("appointments table is ready");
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
            String sql = "SELECT id, patient_id, doctor_id, slot, procedure, price, status "
                    + "FROM appointments ORDER BY id";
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
            String sql = "SELECT id, patient_id, doctor_id, slot, procedure, price, status "
                    + "FROM appointments WHERE id = ?";
            try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setInt(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? toJson(rs) : null;
                }
            }
        }

        static JSONObject insert(int patientId, int doctorId, String slot, String procedure, double price)
                throws SQLException {
            String sql = "INSERT INTO appointments (patient_id, doctor_id, slot, procedure, price) "
                    + "VALUES (?, ?, ?::timestamp, ?, ?) "
                    + "RETURNING id, patient_id, doctor_id, slot, procedure, price, status";
            try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setInt(1, patientId);
                ps.setInt(2, doctorId);
                ps.setString(3, slot);
                ps.setString(4, procedure);
                ps.setBigDecimal(5, BigDecimal.valueOf(price));
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return toJson(rs);
                }
            } catch (SQLException e) {
                if ("23505".equals(e.getSQLState())) {
                    throw new IllegalStateException("this doctor is already booked at this time");
                }
                throw e;
            }
        }

        static boolean cancel(int id) throws SQLException {
            String sql = "DELETE FROM appointments WHERE id = ?";
            try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setInt(1, id);
                return ps.executeUpdate() > 0;
            }
        }

        static JSONObject toJson(ResultSet rs) throws SQLException {
            return new JSONObject()
                    .put("id", rs.getInt("id"))
                    .put("patient_id", rs.getInt("patient_id"))
                    .put("doctor_id", rs.getInt("doctor_id"))
                    .put("slot", rs.getString("slot"))
                    .put("procedure", rs.getString("procedure"))
                    .put("price", rs.getBigDecimal("price"))
                    .put("status", rs.getString("status"));
        }
    }
}