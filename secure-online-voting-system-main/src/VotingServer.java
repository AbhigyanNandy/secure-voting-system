import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;

public class VotingServer {
    // ---------- .env se password load ----------
    static String DB_PASS = loadEnvPassword();
    static String loadEnvPassword() {
        try {
            List<String> lines = Files.readAllLines(Paths.get(".env"));
            for (String line : lines) {
                if (line.startsWith("DB_PASSWORD=")) {
                    return line.substring("DB_PASSWORD=".length()).trim();
                }
            }
        } catch (IOException e) {
            System.err.println("Warning: .env not found. Using default password 'root'.");
        }
        return "root";
    }

    static final String DB_URL = "jdbc:mysql://localhost:3306/voting_system?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC";
    static final String DB_USER = "root";

    // ---------- Session Store ----------
    static Map<String, SessionInfo> sessions = new ConcurrentHashMap<>();
    static class SessionInfo {
        String email;
        String role; // "voter" or "admin"
    }

    // ---------- Password Hashing ----------
    static String generateSalt() {
        SecureRandom random = new SecureRandom();
        byte[] salt = new byte[16];
        random.nextBytes(salt);
        return Base64.getEncoder().encodeToString(salt);
    }

    static String hashPassword(String password, String salt) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(salt.getBytes(StandardCharsets.UTF_8));
            byte[] hashed = md.digest(password.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(hashed);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    // ---------- Database Helper ----------
    static Connection getConnection() throws SQLException {
        try {
            Class.forName("com.mysql.cj.jdbc.Driver");
        } catch (ClassNotFoundException e) {
            throw new SQLException("MySQL JDBC Driver not found");
        }
        return DriverManager.getConnection(DB_URL, DB_USER, DB_PASS);
    }

    // ---------- JSON Helpers ----------
    static Map<String, String> parseFormData(String body) throws UnsupportedEncodingException {
        Map<String, String> params = new HashMap<>();
        if (body == null || body.isEmpty()) return params;
        String[] pairs = body.split("&");
        for (String pair : pairs) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2) {
                params.put(URLDecoder.decode(kv[0], "UTF-8"), URLDecoder.decode(kv[1], "UTF-8"));
            }
        }
        return params;
    }

    static void sendResponse(HttpExchange exchange, int statusCode, String response) throws IOException {
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(statusCode, bytes.length);
        OutputStream os = exchange.getResponseBody();
        os.write(bytes);
        os.close();
    }

    static void sendJson(HttpExchange exchange, int statusCode, Map<String, Object> data) throws IOException {
        StringBuilder json = new StringBuilder("{");
        for (Map.Entry<String, Object> entry : data.entrySet()) {
            if (json.length() > 1) json.append(",");
            json.append("\"").append(entry.getKey()).append("\":");
            Object value = entry.getValue();
            if (value instanceof String) json.append("\"").append(value).append("\"");
            else json.append(value.toString());
        }
        json.append("}");
        sendResponse(exchange, statusCode, json.toString());
    }

    static String getCookie(HttpExchange exchange, String name) {
        String cookieHeader = exchange.getRequestHeaders().getFirst("Cookie");
        if (cookieHeader != null) {
            for (String cookie : cookieHeader.split(";")) {
                String[] parts = cookie.trim().split("=", 2);
                if (parts.length == 2 && parts[0].equals(name)) return parts[1];
            }
        }
        return null;
    }

    static void setSessionCookie(HttpExchange exchange, String token) {
        exchange.getResponseHeaders().add("Set-Cookie", "session=" + token + "; Path=/; HttpOnly; SameSite=Strict");
    }

    static SessionInfo getSession(HttpExchange exchange) {
        String token = getCookie(exchange, "session");
        return token != null ? sessions.get(token) : null;
    }

    // ---------- Static File Handler ----------
    static class StaticFileHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/") || path.isEmpty()) path = "/index.html";
            String relativePath = "web" + path;
            File file = new File(relativePath).getCanonicalFile();
            if (!file.exists() || file.isDirectory()) {
                String response = "404 Not Found";
                exchange.sendResponseHeaders(404, response.length());
                OutputStream os = exchange.getResponseBody();
                os.write(response.getBytes());
                os.close();
                return;
            }
            String contentType = "text/html";
            if (path.endsWith(".css")) contentType = "text/css";
            else if (path.endsWith(".js")) contentType = "application/javascript";
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.sendResponseHeaders(200, file.length());
            FileInputStream fis = new FileInputStream(file);
            OutputStream os = exchange.getResponseBody();
            byte[] buffer = new byte[4096];
            int bytesRead;
            while ((bytesRead = fis.read(buffer)) != -1) os.write(buffer, 0, bytesRead);
            fis.close();
            os.close();
        }
    }

    // ---------- Voter Register ----------
    static class RegisterHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equals(exchange.getRequestMethod())) {
                sendResponse(exchange, 405, "Method Not Allowed"); return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> params = parseFormData(body);
            String name = params.get("name");
            String email = params.get("email");
            String voterId = params.get("voterId");
            String password = params.get("password");
            if (name == null || email == null || voterId == null || password == null ||
                name.trim().isEmpty() || email.trim().isEmpty() || voterId.trim().isEmpty() || password.length() < 6) {
                sendJson(exchange, 400, Map.of("error", "Invalid input"));
                return;
            }
            email = email.trim().toLowerCase();
            String salt = generateSalt();
            String hash = hashPassword(password, salt);
            String sql = "INSERT INTO voters (full_name, email, voter_id_card, password_hash, salt) VALUES (?, ?, ?, ?, ?)";
            try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, name.trim());
                ps.setString(2, email);
                ps.setString(3, voterId.trim());
                ps.setString(4, hash);
                ps.setString(5, salt);
                ps.executeUpdate();
                sendJson(exchange, 200, Map.of("message", "Registration successful"));
            } catch (SQLIntegrityConstraintViolationException e) {
                sendJson(exchange, 409, Map.of("error", "Email or Voter ID already registered"));
            } catch (SQLException e) {
                sendJson(exchange, 500, Map.of("error", "Database error"));
            }
        }
    }

    // ---------- Voter Login ----------
    static class LoginHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equals(exchange.getRequestMethod())) {
                sendResponse(exchange, 405, "Method Not Allowed"); return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> params = parseFormData(body);
            String email = params.get("email");
            String password = params.get("password");
            if (email == null || password == null) {
                sendJson(exchange, 400, Map.of("error", "Email and password required")); return;
            }
            email = email.trim().toLowerCase();
            String sql = "SELECT voter_id, full_name, password_hash, salt FROM voters WHERE email = ?";
            try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, email);
                ResultSet rs = ps.executeQuery();
                if (rs.next() && hashPassword(password, rs.getString("salt")).equals(rs.getString("password_hash"))) {
                    String token = UUID.randomUUID().toString();
                    SessionInfo si = new SessionInfo();
                    si.email = email;
                    si.role = "voter";
                    sessions.put(token, si);
                    setSessionCookie(exchange, token);
                    Map<String, Object> resp = new HashMap<>();
                    resp.put("message", "Login successful");
                    resp.put("name", rs.getString("full_name"));
                    sendJson(exchange, 200, resp);
                } else {
                    sendJson(exchange, 401, Map.of("error", "Invalid credentials"));
                }
            } catch (SQLException e) {
                sendJson(exchange, 500, Map.of("error", "Database error"));
            }
        }
    }

    // ---------- Admin Login ----------
        // ---------- Admin Login (Hardcoded - 100% Working) ----------
    static class AdminLoginHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equals(exchange.getRequestMethod())) {
                sendResponse(exchange, 405, "Method Not Allowed"); return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> params = parseFormData(body);
            String username = params.get("username");
            String password = params.get("password");
            
            // HARDCODED ADMIN CHECK - Database se nahi
            if ("admin".equals(username) && "admin123".equals(password)) {
                String token = UUID.randomUUID().toString();
                SessionInfo si = new SessionInfo();
                si.email = username;
                si.role = "admin";
                sessions.put(token, si);
                setSessionCookie(exchange, token);
                sendJson(exchange, 200, Map.of("message", "Admin login successful"));
            } else {
                sendJson(exchange, 401, Map.of("error", "Invalid credentials"));
            }
        }
    }

    // ---------- Logout ----------
    static class LogoutHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String token = getCookie(exchange, "session");
            if (token != null) {
                sessions.remove(token);
                exchange.getResponseHeaders().add("Set-Cookie", "session=; Path=/; HttpOnly; Max-Age=0");
            }
            sendJson(exchange, 200, Map.of("message", "Logged out"));
        }
    }

    // ---------- Get Elections (for voter) ----------
    static class ElectionsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equals(exchange.getRequestMethod())) {
                sendResponse(exchange, 405, "Method Not Allowed"); return;
            }
            String sql = "SELECT election_id, title, description, status FROM elections ORDER BY election_id";
            try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                StringBuilder json = new StringBuilder("[");
                boolean first = true;
                while (rs.next()) {
                    if (!first) json.append(",");
                    first = false;
                    json.append("{");
                    json.append("\"id\":").append(rs.getInt("election_id")).append(",");
                    json.append("\"title\":\"").append(rs.getString("title")).append("\",");
                    json.append("\"description\":\"").append(rs.getString("description")).append("\",");
                    json.append("\"status\":\"").append(rs.getString("status")).append("\"");
                    json.append("}");
                }
                json.append("]");
                sendResponse(exchange, 200, json.toString());
            } catch (SQLException e) {
                sendJson(exchange, 500, Map.of("error", "Database error"));
            }
        }
    }

    // ---------- Get Candidates for Election ----------
    static class CandidatesHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equals(exchange.getRequestMethod())) {
                sendResponse(exchange, 405, "Method Not Allowed"); return;
            }
            String query = exchange.getRequestURI().getQuery();
            String electionId = null;
            if (query != null) {
                for (String param : query.split("&")) {
                    String[] kv = param.split("=");
                    if (kv.length == 2 && kv[0].equals("electionId")) electionId = kv[1];
                }
            }
            if (electionId == null) { sendJson(exchange, 400, Map.of("error", "electionId required")); return; }
            String sql = "SELECT candidate_id, name, party, symbol, vote_count FROM candidates WHERE election_id = ? ORDER BY candidate_id";
            try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, Integer.parseInt(electionId));
                ResultSet rs = ps.executeQuery();
                StringBuilder json = new StringBuilder("[");
                boolean first = true;
                while (rs.next()) {
                    if (!first) json.append(",");
                    first = false;
                    json.append("{");
                    json.append("\"id\":").append(rs.getInt("candidate_id")).append(",");
                    json.append("\"name\":\"").append(rs.getString("name")).append("\",");
                    json.append("\"party\":\"").append(rs.getString("party")).append("\",");
                    json.append("\"symbol\":\"").append(rs.getString("symbol")).append("\",");
                    json.append("\"votes\":").append(rs.getInt("vote_count"));
                    json.append("}");
                }
                json.append("]");
                sendResponse(exchange, 200, json.toString());
            } catch (SQLException e) {
                sendJson(exchange, 500, Map.of("error", "Database error"));
            }
        }
    }

    // ---------- Cast Vote ----------
    static class VoteHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equals(exchange.getRequestMethod())) {
                sendResponse(exchange, 405, "Method Not Allowed"); return;
            }
            SessionInfo session = getSession(exchange);
            if (session == null || !session.role.equals("voter")) {
                sendJson(exchange, 401, Map.of("error", "Unauthorized")); return;
            }
            String email = session.email;
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> params = parseFormData(body);
            if (params.get("electionId") == null || params.get("candidateId") == null) {
                sendJson(exchange, 400, Map.of("error", "electionId and candidateId required")); return;
            }
            int electionId = Integer.parseInt(params.get("electionId"));
            int candidateId = Integer.parseInt(params.get("candidateId"));
            Connection conn = null;
            try {
                conn = getConnection();
                conn.setAutoCommit(false);
                // Get voter_id
                String voterSql = "SELECT voter_id FROM voters WHERE email = ? FOR UPDATE";
                PreparedStatement voterPs = conn.prepareStatement(voterSql);
                voterPs.setString(1, email);
                ResultSet voterRs = voterPs.executeQuery();
                if (!voterRs.next()) {
                    conn.rollback();
                    sendJson(exchange, 404, Map.of("error", "Voter not found"));
                    return;
                }
                int voterId = voterRs.getInt("voter_id");
                // Check if already voted in this election
                String checkSql = "SELECT COUNT(*) FROM votes WHERE voter_id = ? AND election_id = ?";
                PreparedStatement checkPs = conn.prepareStatement(checkSql);
                checkPs.setInt(1, voterId);
                checkPs.setInt(2, electionId);
                ResultSet checkRs = checkPs.executeQuery();
                checkRs.next();
                if (checkRs.getInt(1) > 0) {
                    conn.rollback();
                    sendJson(exchange, 409, Map.of("error", "You have already voted in this election"));
                    return;
                }
                // Insert vote
                String insertSql = "INSERT INTO votes (voter_id, election_id, candidate_id) VALUES (?, ?, ?)";
                PreparedStatement insertPs = conn.prepareStatement(insertSql);
                insertPs.setInt(1, voterId);
                insertPs.setInt(2, electionId);
                insertPs.setInt(3, candidateId);
                insertPs.executeUpdate();
                // Increment candidate vote count
                String updateCandSql = "UPDATE candidates SET vote_count = vote_count + 1 WHERE candidate_id = ?";
                PreparedStatement updateCandPs = conn.prepareStatement(updateCandSql);
                updateCandPs.setInt(1, candidateId);
                updateCandPs.executeUpdate();
                conn.commit();
                sendJson(exchange, 200, Map.of("message", "Vote recorded successfully"));
            } catch (SQLException e) {
                if (conn != null) try { conn.rollback(); } catch (SQLException ex) {}
                sendJson(exchange, 500, Map.of("error", "Voting failed"));
            } finally {
                if (conn != null) try { conn.close(); } catch (SQLException e) {}
            }
        }
    }

    // ---------- Results for Election ----------
    static class ResultsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equals(exchange.getRequestMethod())) {
                sendResponse(exchange, 405, "Method Not Allowed"); return;
            }
            String query = exchange.getRequestURI().getQuery();
            String electionId = null;
            if (query != null) {
                for (String param : query.split("&")) {
                    String[] kv = param.split("=");
                    if (kv.length == 2 && kv[0].equals("electionId")) electionId = kv[1];
                }
            }
            if (electionId == null) { sendJson(exchange, 400, Map.of("error", "electionId required")); return; }
            String sql = "SELECT c.candidate_id, c.name, c.party, c.symbol, c.vote_count " +
                         "FROM candidates c WHERE c.election_id = ? ORDER BY c.vote_count DESC";
            try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, Integer.parseInt(electionId));
                ResultSet rs = ps.executeQuery();
                StringBuilder json = new StringBuilder("[");
                boolean first = true;
                while (rs.next()) {
                    if (!first) json.append(",");
                    first = false;
                    json.append("{");
                    json.append("\"id\":").append(rs.getInt("candidate_id")).append(",");
                    json.append("\"name\":\"").append(rs.getString("name")).append("\",");
                    json.append("\"party\":\"").append(rs.getString("party")).append("\",");
                    json.append("\"symbol\":\"").append(rs.getString("symbol")).append("\",");
                    json.append("\"votes\":").append(rs.getInt("vote_count"));
                    json.append("}");
                }
                json.append("]");
                sendResponse(exchange, 200, json.toString());
            } catch (SQLException e) {
                sendJson(exchange, 500, Map.of("error", "Database error"));
            }
        }
    }

    // ---------- Admin: Get Elections with Stats ----------
    static class AdminElectionsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            SessionInfo session = getSession(exchange);
            if (session == null || !session.role.equals("admin")) {
                sendJson(exchange, 401, Map.of("error", "Unauthorized")); return;
            }
            String sql = "SELECT e.election_id, e.title, e.description, e.status, " +
                         "(SELECT COUNT(*) FROM candidates c WHERE c.election_id = e.election_id) as candidate_count, " +
                         "(SELECT COUNT(*) FROM votes v WHERE v.election_id = e.election_id) as vote_count " +
                         "FROM elections e ORDER BY e.election_id";
            try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                StringBuilder json = new StringBuilder("[");
                boolean first = true;
                while (rs.next()) {
                    if (!first) json.append(",");
                    first = false;
                    json.append("{");
                    json.append("\"id\":").append(rs.getInt("election_id")).append(",");
                    json.append("\"title\":\"").append(rs.getString("title")).append("\",");
                    json.append("\"description\":\"").append(rs.getString("description")).append("\",");
                    json.append("\"status\":\"").append(rs.getString("status")).append("\",");
                    json.append("\"candidateCount\":").append(rs.getInt("candidate_count")).append(",");
                    json.append("\"voteCount\":").append(rs.getInt("vote_count"));
                    json.append("}");
                }
                json.append("]");
                sendResponse(exchange, 200, json.toString());
            } catch (SQLException e) {
                sendJson(exchange, 500, Map.of("error", "Database error"));
            }
        }
    }

    // ---------- Admin: Create Election ----------
    static class AdminCreateElectionHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            SessionInfo session = getSession(exchange);
            if (session == null || !session.role.equals("admin")) {
                sendJson(exchange, 401, Map.of("error", "Unauthorized")); return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> params = parseFormData(body);
            String title = params.get("title");
            String description = params.get("description");
            String status = params.get("status") != null ? params.get("status") : "UPCOMING";
            if (title == null || title.trim().isEmpty()) {
                sendJson(exchange, 400, Map.of("error", "Title required")); return;
            }
            String sql = "INSERT INTO elections (title, description, status) VALUES (?, ?, ?)";
            try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, title.trim());
                ps.setString(2, description);
                ps.setString(3, status);
                ps.executeUpdate();
                sendJson(exchange, 200, Map.of("message", "Election created"));
            } catch (SQLException e) {
                sendJson(exchange, 500, Map.of("error", "Database error"));
            }
        }
    }

    // ---------- Admin: Delete Election ----------
    static class AdminDeleteElectionHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            SessionInfo session = getSession(exchange);
            if (session == null || !session.role.equals("admin")) {
                sendJson(exchange, 401, Map.of("error", "Unauthorized")); return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> params = parseFormData(body);
            if (params.get("id") == null) { sendJson(exchange, 400, Map.of("error", "id required")); return; }
            int electionId = Integer.parseInt(params.get("id"));
            String sql = "DELETE FROM elections WHERE election_id = ?";
            try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, electionId);
                int affected = ps.executeUpdate();
                if (affected > 0) sendJson(exchange, 200, Map.of("message", "Election deleted"));
                else sendJson(exchange, 404, Map.of("error", "Election not found"));
            } catch (SQLException e) {
                sendJson(exchange, 500, Map.of("error", "Database error"));
            }
        }
    }

    // ---------- Admin: Add Candidate ----------
    static class AdminAddCandidateHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            SessionInfo session = getSession(exchange);
            if (session == null || !session.role.equals("admin")) {
                sendJson(exchange, 401, Map.of("error", "Unauthorized")); return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> params = parseFormData(body);
            if (params.get("electionId") == null || params.get("name") == null || params.get("party") == null) {
                sendJson(exchange, 400, Map.of("error", "electionId, name, party required")); return;
            }
            int electionId = Integer.parseInt(params.get("electionId"));
            String name = params.get("name");
            String party = params.get("party");
            String symbol = params.get("symbol") != null ? params.get("symbol") : "🗳️";
            String sql = "INSERT INTO candidates (election_id, name, party, symbol) VALUES (?, ?, ?, ?)";
            try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, electionId);
                ps.setString(2, name);
                ps.setString(3, party);
                ps.setString(4, symbol);
                ps.executeUpdate();
                sendJson(exchange, 200, Map.of("message", "Candidate added"));
            } catch (SQLException e) {
                sendJson(exchange, 500, Map.of("error", "Database error"));
            }
        }
    }

    // ---------- Admin: Delete Candidate ----------
    static class AdminDeleteCandidateHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            SessionInfo session = getSession(exchange);
            if (session == null || !session.role.equals("admin")) {
                sendJson(exchange, 401, Map.of("error", "Unauthorized")); return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> params = parseFormData(body);
            if (params.get("id") == null) { sendJson(exchange, 400, Map.of("error", "id required")); return; }
            int candidateId = Integer.parseInt(params.get("id"));
            String sql = "DELETE FROM candidates WHERE candidate_id = ?";
            try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, candidateId);
                int affected = ps.executeUpdate();
                if (affected > 0) sendJson(exchange, 200, Map.of("message", "Candidate deleted"));
                else sendJson(exchange, 404, Map.of("error", "Candidate not found"));
            } catch (SQLException e) {
                sendJson(exchange, 500, Map.of("error", "Database error"));
            }
        }
    }

    // ---------- Admin: Voters List ----------
    static class VotersListHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            SessionInfo session = getSession(exchange);
            if (session == null || !session.role.equals("admin")) {
                sendJson(exchange, 401, Map.of("error", "Unauthorized")); return;
            }
            String sql = "SELECT voter_id, full_name, email, voter_id_card, has_voted FROM voters ORDER BY voter_id";
            try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                StringBuilder json = new StringBuilder("[");
                boolean first = true;
                while (rs.next()) {
                    if (!first) json.append(",");
                    first = false;
                    json.append("{");
                    json.append("\"id\":").append(rs.getInt("voter_id")).append(",");
                    json.append("\"name\":\"").append(rs.getString("full_name")).append("\",");
                    json.append("\"email\":\"").append(rs.getString("email")).append("\",");
                    json.append("\"voterId\":\"").append(rs.getString("voter_id_card")).append("\",");
                    json.append("\"hasVoted\":").append(rs.getBoolean("has_voted"));
                    json.append("}");
                }
                json.append("]");
                sendResponse(exchange, 200, json.toString());
            } catch (SQLException e) {
                sendJson(exchange, 500, Map.of("error", "Database error"));
            }
        }
    }

    // ---------- Default Admin Creator ----------
    static void createDefaultAdmin() {
        try (Connection conn = getConnection()) {
            String checkSql = "SELECT COUNT(*) FROM admin";
            PreparedStatement checkPs = conn.prepareStatement(checkSql);
            ResultSet rs = checkPs.executeQuery();
            rs.next();
            int count = rs.getInt(1);
            if (count == 0) {
                String salt = generateSalt();
                String hash = hashPassword("admin123", salt);
                String insertSql = "INSERT INTO admin (username, password_hash, salt) VALUES (?, ?, ?)";
                PreparedStatement ps = conn.prepareStatement(insertSql);
                ps.setString(1, "admin");
                ps.setString(2, hash);
                ps.setString(3, salt);
                ps.executeUpdate();
                System.out.println("=== DEFAULT ADMIN CREATED ===");
                System.out.println("Username: admin");
                System.out.println("Password: admin123");
                System.out.println("=============================");
            } else {
                System.out.println("Admin already exists");
            }
        } catch (SQLException e) {
            System.err.println("Warning: Could not create default admin: " + e.getMessage());
        }
    }

    // ---------- Main ----------
    public static void main(String[] args) throws IOException {
        // Admin auto-create (if not exists)
        createDefaultAdmin();

        int port = 8080;
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);

        server.createContext("/api/register", new RegisterHandler());
        server.createContext("/api/login", new LoginHandler());
        server.createContext("/api/admin/login", new AdminLoginHandler());
        server.createContext("/api/logout", new LogoutHandler());
        server.createContext("/api/elections", new ElectionsHandler());
        server.createContext("/api/candidates", new CandidatesHandler());
        server.createContext("/api/vote", new VoteHandler());
        server.createContext("/api/results", new ResultsHandler());
        server.createContext("/api/admin/elections", new AdminElectionsHandler());
        server.createContext("/api/admin/elections/create", new AdminCreateElectionHandler());
        server.createContext("/api/admin/elections/delete", new AdminDeleteElectionHandler());
        server.createContext("/api/admin/candidates/add", new AdminAddCandidateHandler());
        server.createContext("/api/admin/candidates/delete", new AdminDeleteCandidateHandler());
        server.createContext("/api/admin/voters", new VotersListHandler());
        server.createContext("/", new StaticFileHandler());

        server.setExecutor(Executors.newFixedThreadPool(10));
        server.start();
        System.out.println("Server started on http://localhost:" + port);
    }
}