package com.example.login.security;

import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Date;

@Component
public class JwtUtil {
        private final long EXPIRATION_TIME = 1000L * 60 * 60 * 2;

    @Value("${jwt.public-key}")
    private String publicKeyString;

    private PublicKey publicKey;

    @PostConstruct
    public void init() {
        try{
            byte[] publicBytes = decodePemToBytes(publicKeyString);

            this.publicKey = getPublicKey(publicBytes);
        }catch(Exception e){
            throw new IllegalStateException("JWT 키 초기화에 실패했습니다.", e);
        }
    }

    /**
     * 토큰에서 사용자 이메일(Subject) 추출
     */
    public String getEmailFromToken(String token) {
        return Jwts.parser()
                .verifyWith(publicKey)
                .build()
                .parseSignedClaims(token)
                .getPayload()
                .getSubject();
    }

    /**
     * 토큰 유효성 및 만료 여부 검증
     */
    public boolean validateToken(String token) {
        try {
            Jwts.parser().verifyWith(publicKey).build().parseSignedClaims(token);
            return true;
        } catch (JwtException | IllegalArgumentException e) {
            return false;
        }
    }
    // 토큰에서 사용자 ID 추출
    public Long getUserIdFromToken(String token){
        String subject = Jwts.parser()
                .verifyWith(publicKey)
                .build()
                .parseSignedClaims(token)
                .getPayload()
                .getSubject();
        return Long.valueOf(subject);
    }
    // 토큰에서 닉네임 추출
    public String getNicknameFromToken(String token){
        return Jwts.parser()
                .verifyWith(publicKey)
                .build()
                .parseSignedClaims(token)
                .getPayload()
                .get("nickname", String.class);
    }
    // 토큰에서 버전 추출. ver 가 없는 옛 토큰은 0. JSON 숫자는 Integer 로 올 수 있어 Number 로 받는다
    public long getVersionFromToken(String token){
        Object ver = Jwts.parser()
                .verifyWith(publicKey)
                .build()
                .parseSignedClaims(token)
                .getPayload()
                .get("ver");
        return ver instanceof Number n ? n.longValue() : 0L;
    }
    // 토큰에서 역할 추출
    public String getRoleFromToken(String token) {
        return Jwts.parser()
                .verifyWith(publicKey)
                .build()
                .parseSignedClaims(token)
                .getPayload()
                .get("role", String.class);
    }
    // PEM 형식 문자열(또는 순수 Base64 문자열)을 byte[]로 디코딩
    private byte[] decodePemToBytes(String keyString) {
        String cleanBase64 = keyString
                .replaceAll("-----BEGIN [A-Z ]+-----", "")
                .replaceAll("-----END [A-Z ]+-----", "")
                .replaceAll("\\s", ""); // 줄바꿈(\n, \r) 및 공백 제거
        return Base64.getDecoder().decode(cleanBase64);
    }
    // 퍼블릭 키 변환
    private PublicKey getPublicKey(byte[] keyBytes) throws Exception{
        // x509스펙으로 래핑
        X509EncodedKeySpec spec = new X509EncodedKeySpec(keyBytes);
        //  key factory를 통해 publickey 객체 생성
        KeyFactory keyFactory = KeyFactory.getInstance("EC");
        return keyFactory.generatePublic(spec);
    }
}
