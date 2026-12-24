package com.example.postfeed.global.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Optional;

@Component
public class JwtUtil {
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

    /** 검증을 통과한 토큰에서 꺼낸 값. ver 가 없는 옛 토큰은 version 0 */
    public record AccessToken(Long userId, String role, long version) {}

    /**
     * 서명·만료를 검증하고 값을 꺼낸다. 유효하지 않으면 empty.
     * 검증과 값 꺼내기를 한 번에 한다: 나눠 부르면 요청마다 서명 검증이 여러 번 돌고,
     * 검증 통과 직후 만료되면 다음 호출이 예외를 던져 401 이 아니라 500 이 된다.
     */
    public Optional<AccessToken> parse(String token) {
        try {
            Claims claims = Jwts.parser().verifyWith(publicKey).build()
                    .parseSignedClaims(token).getPayload();
            // JSON 숫자는 작으면 Integer 로 읽히므로 Number 로 받아 long 으로 바꾼다
            long version = claims.get("ver") instanceof Number n ? n.longValue() : 0L;
            return Optional.of(new AccessToken(
                    Long.valueOf(claims.getSubject()), claims.get("role", String.class), version));
        } catch (JwtException | IllegalArgumentException e) {
            return Optional.empty();
        }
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
