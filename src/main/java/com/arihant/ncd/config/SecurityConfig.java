package com.arihant.ncd.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.filter.OncePerRequestFilter;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

@Configuration
public class SecurityConfig {
    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, TokenService tokens) throws Exception {
        return http.csrf(c -> c.disable()).httpBasic(c -> c.disable()).formLogin(c -> c.disable())
                .sessionManagement(c -> c.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a.requestMatchers("/healthz", "/readyz", "/metrics", "/actuator/**", "/auth/token").permitAll()
                        .requestMatchers(HttpMethod.GET, "/issues/*").permitAll()
                        .requestMatchers(HttpMethod.POST, "/clients", "/issues", "/issues/*/close").permitAll()
                        .anyRequest().authenticated())
                .addFilterBefore(new JwtFilter(tokens), org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter.class)
                .build();
    }

    @Bean TokenService tokenService(@Value("${app.security.jwt-secret:local-development-jwt-secret-change-before-deploy-0123456789}") String secret,
                                    @Value("${app.security.jwt-ttl-minutes:30}") long ttl) {
        return new TokenService(secret, ttl);
    }

    static class JwtFilter extends OncePerRequestFilter {
        private final TokenService tokens;
        JwtFilter(TokenService tokens) { this.tokens = tokens; }
        @Override protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, java.io.IOException {
            String auth = req.getHeader("Authorization");
            if (auth != null && auth.startsWith("Bearer ")) {
                try {
                    String subject = tokens.verify(auth.substring(7));
                    SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(subject, null, List.of(new SimpleGrantedAuthority("INVESTOR"))));
                } catch (RuntimeException ignored) { SecurityContextHolder.clearContext(); }
            }
            chain.doFilter(req, res);
        }
    }

    public static class TokenService {
        private final byte[] key; private final long ttl;
        TokenService(String secret, long ttl) { this.key = secret.getBytes(StandardCharsets.UTF_8); this.ttl = ttl; }
        public String issue(String subject) {
            long exp = System.currentTimeMillis()/1000 + ttl*60;
            String header = enc("{\"alg\":\"HS256\",\"typ\":\"JWT\"}");
            String payload = enc("{\"sub\":\"" + subject + "\",\"exp\":" + exp + "}");
            String body = header + "." + payload;
            return body + "." + sign(body);
        }
        public String verify(String token) {
            String[] p = token.split("\\.");
            if (p.length != 3 || !constant(sign(p[0]+"."+p[1]), p[2])) throw new IllegalArgumentException("Invalid token");
            String json = new String(Base64.getUrlDecoder().decode(p[1]), StandardCharsets.UTF_8);
            java.util.regex.Matcher sub = java.util.regex.Pattern.compile("\\\"sub\\\":\\\"([^\\\"]+)\\\"").matcher(json);
            java.util.regex.Matcher exp = java.util.regex.Pattern.compile("\\\"exp\\\":(\\d+)").matcher(json);
            if (!sub.find() || !exp.find() || Long.parseLong(exp.group(1)) < System.currentTimeMillis()/1000) throw new IllegalArgumentException("Expired token");
            return sub.group(1);
        }
        private String sign(String value) { try { Mac mac=Mac.getInstance("HmacSHA256"); mac.init(new SecretKeySpec(key,"HmacSHA256")); return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(value.getBytes(StandardCharsets.UTF_8))); } catch(Exception e){ throw new IllegalStateException(e); } }
        private String enc(String s) { return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8)); }
        private boolean constant(String a,String b) { return java.security.MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8),b.getBytes(StandardCharsets.UTF_8)); }
    }
}
