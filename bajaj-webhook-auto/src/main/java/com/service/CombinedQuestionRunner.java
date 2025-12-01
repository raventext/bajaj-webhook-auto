package com.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.net.URI;

@Component
public class CombinedQuestionRunner implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(CombinedQuestionRunner.class);

    private final RestTemplate restTemplate;

    public CombinedQuestionRunner(RestTemplate restTemplate) {
        this.restTemplate = restTemplate;
    }

    @Value("${app.generateWebhookUrl}")
    private String generateWebhookUrl;

    @Value("${app.name}")
    private String name;

    @Value("${app.regNo}")
    private String regNo;

    @Value("${app.email}")
    private String email;

    @Value("${app.question:2}")
    private int questionNumber;

    // ---------- SQL for Question 1 (Postgres style) ----------
    // This is the solution I provided earlier: per-department highest-salary
    // employee excluding payments on day=1
    private static final String QUESTION1_SQL = "WITH emp_pay_sum AS ( " +
            "  SELECT p.emp_id, SUM(p.amount) AS total_salary " +
            "  FROM payments p " +
            "  WHERE EXTRACT(DAY FROM p.payment_time) <> 1 " +
            "  GROUP BY p.emp_id " +
            "), dept_emp AS ( " +
            "  SELECT d.department_id, d.department_name, e.emp_id, " +
            "         e.first_name || ' ' || e.last_name AS employee_name, " +
            "         e.dob, COALESCE(ep.total_salary, 0) AS salary " +
            "  FROM department d " +
            "  JOIN employee e ON e.department = d.department_id " +
            "  LEFT JOIN emp_pay_sum ep ON ep.emp_id = e.emp_id " +
            "), ranked AS ( " +
            "  SELECT department_name, salary, employee_name, dob, " +
            "         ROW_NUMBER() OVER (PARTITION BY department_name ORDER BY salary DESC, emp_id ASC) AS rn " +
            "  FROM dept_emp " +
            ") " +
            "SELECT department_name AS DEPARTMENT_NAME, salary AS SALARY, employee_name AS EMPLOYEE_NAME, " +
            "       date_part('year', age(current_date, dob))::int AS AGE " +
            "FROM ranked WHERE rn = 1 ORDER BY department_name;";

    // ---------- SQL templates for Question 2 ----------
    // PostgreSQL variant (even last two digits)
    private static final String QUESTION2_POSTGRES_SQL = "WITH high_paid AS ( " +
            "  SELECT e.emp_id, e.first_name || ' ' || e.last_name AS name, e.dob, e.department " +
            "  FROM employee e JOIN payments p ON p.emp_id = e.emp_id " +
            "  WHERE p.amount > 70000 " +
            "  GROUP BY e.emp_id, e.first_name, e.last_name, e.dob, e.department " +
            ") " +
            "SELECT d.department_name AS DEPARTMENT_NAME, " +
            "       ROUND(AVG(date_part('year', age(current_date, hp.dob)))::numeric,2) AS AVERAGE_AGE, " +
            "       ( " +
            "         SELECT string_agg(name, ', ') FROM ( " +
            "           SELECT name FROM high_paid hp2 WHERE hp2.department = d.department_id ORDER BY name LIMIT 10 " +
            "         ) t " +
            "       ) AS EMPLOYEE_LIST " +
            "FROM department d " +
            "LEFT JOIN high_paid hp ON hp.department = d.department_id " +
            "GROUP BY d.department_id, d.department_name " +
            "ORDER BY d.department_id DESC;";

    // MySQL variant (odd last two digits)
    private static final String QUESTION2_MYSQL_SQL = "WITH high_paid AS ( " +
            "  SELECT e.emp_id, CONCAT(e.first_name, ' ', e.last_name) AS name, e.dob, e.department " +
            "  FROM employee e JOIN payments p ON p.emp_id = e.emp_id " +
            "  WHERE p.amount > 70000 " +
            "  GROUP BY e.emp_id, e.first_name, e.last_name, e.dob, e.department " +
            ") " +
            "SELECT d.department_name AS DEPARTMENT_NAME, " +
            "       AVG( (YEAR(CURDATE()) - YEAR(hp.dob)) - (DATE_FORMAT(CURDATE(), '%m%d') < DATE_FORMAT(hp.dob, '%m%d')) ) AS AVERAGE_AGE, "
            +
            "       ( " +
            "         SELECT GROUP_CONCAT(name SEPARATOR ', ') FROM ( " +
            "           SELECT name FROM high_paid hp2 WHERE hp2.department = d.department_id ORDER BY name LIMIT 10 " +
            "         ) t " +
            "       ) AS EMPLOYEE_LIST " +
            "FROM department d " +
            "LEFT JOIN high_paid hp ON hp.department = d.department_id " +
            "GROUP BY d.department_id, d.department_name " +
            "ORDER BY d.department_id DESC;";

    @Override
    public void run(ApplicationArguments args) {
        try {
            log.info("CombinedQuestionRunner starting. Will request webhook and submit SQL for question {}",
                    questionNumber);

            // 1) call generateWebhook to obtain webhook + token
            GenerateWebhookRequest req = new GenerateWebhookRequest(name, regNo, email);
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            HttpEntity<GenerateWebhookRequest> entity = new HttpEntity<>(req, headers);

            ResponseEntity<GenerateWebhookResponse> resp = restTemplate.postForEntity(URI.create(generateWebhookUrl),
                    entity, GenerateWebhookResponse.class);

            if (!resp.getStatusCode().is2xxSuccessful() || resp.getBody() == null) {
                log.error("Failed to get webhook. Status: {} Body: {}", resp.getStatusCode(), resp.getBody());
                return;
            }

            GenerateWebhookResponse gw = resp.getBody();
            String webhookUrl = gw.getWebhook();
            String accessToken = gw.getAccessToken();
            log.info("Received webhook: {} ; accessToken length: {}", webhookUrl,
                    accessToken == null ? 0 : accessToken.length());

            String finalSql;
            if (questionNumber == 1) {
                // use prepared SQL1
                finalSql = QUESTION1_SQL;
                log.info("Selected Question 1 SQL to submit.");
            } else {
                // questionNumber == 2: choose SQL based on last two digits parity
                String digits = regNo.replaceAll("\\D+", "");
                int lastTwo = 0;
                if (digits.length() >= 2)
                    lastTwo = Integer.parseInt(digits.substring(digits.length() - 2));
                else if (digits.length() == 1)
                    lastTwo = Integer.parseInt(digits);

                boolean even = (lastTwo % 2 == 0);
                finalSql = even ? QUESTION2_POSTGRES_SQL : QUESTION2_MYSQL_SQL;
                log.info("Question 2 chosen. regNo digits='{}', lastTwo={}, even={} -> using {} SQL variant.",
                        digits, lastTwo, even, even ? "Postgres" : "MySQL");
            }

            // Prepare submission
            String targetUrl = (webhookUrl != null && !webhookUrl.isBlank())
                    ? webhookUrl
                    : "https://bfhldevapigw.healthrx.co.in/hiring/testWebhook/JAVA";

            HttpHeaders submitHeaders = new HttpHeaders();
            submitHeaders.setContentType(MediaType.APPLICATION_JSON);

            // Many endpoints expect "Bearer <token>", but the PDF said put accessToken in
            // Authorization header as-is.
            // If you get 401, change to submitHeaders.setBearerAuth(accessToken);
            if (accessToken != null) {
                submitHeaders.set("Authorization", accessToken);
            }

            String safeSql = finalSql.replace("\"", "\\\"");
            String bodyJson = String.format("{\"finalQuery\": \"%s\"}", safeSql);

            HttpEntity<String> submitEntity = new HttpEntity<>(bodyJson, submitHeaders);

            log.info("Submitting SQL to {}", targetUrl);
            ResponseEntity<String> submitResp = restTemplate.postForEntity(URI.create(targetUrl), submitEntity,
                    String.class);
            log.info("Submission returned status: {} body: {}", submitResp.getStatusCode(), submitResp.getBody());

        } catch (Exception ex) {
            log.error("CombinedQuestionRunner failed: {}", ex.getMessage(), ex);
        }
    }

    // Local DTOs so this module compiles without the external com.example.bajaj
    // package
    public static class GenerateWebhookRequest {
        private String name;
        private String regNo;
        private String email;

        public GenerateWebhookRequest() {
        }

        public GenerateWebhookRequest(String name, String regNo, String email) {
            this.name = name;
            this.regNo = regNo;
            this.email = email;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getRegNo() {
            return regNo;
        }

        public void setRegNo(String regNo) {
            this.regNo = regNo;
        }

        public String getEmail() {
            return email;
        }

        public void setEmail(String email) {
            this.email = email;
        }
    }

    public static class GenerateWebhookResponse {
        private String webhook;
        private String accessToken;

        public GenerateWebhookResponse() {
        }

        public GenerateWebhookResponse(String webhook, String accessToken) {
            this.webhook = webhook;
            this.accessToken = accessToken;
        }

        public String getWebhook() {
            return webhook;
        }

        public void setWebhook(String webhook) {
            this.webhook = webhook;
        }

        public String getAccessToken() {
            return accessToken;
        }

        public void setAccessToken(String accessToken) {
            this.accessToken = accessToken;
        }
    }
}
