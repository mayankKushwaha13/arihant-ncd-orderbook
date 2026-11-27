package com.arihant.ncd.config;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
@Component
public class PanHasher {
 private final String secret;
 public PanHasher(@Value("${app.security.pan-hmac-secret:local-development-pan-secret-change-before-deploy-0123456789}") String secret){this.secret=secret;}
 public String hash(String pan){try{Mac m=Mac.getInstance("HmacSHA256");m.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));return HexFormat.of().formatHex(m.doFinal(pan.toUpperCase().getBytes(StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}}
 public String mask(String pan){return pan.substring(0,3)+"XXXX"+pan.substring(7);}
}
