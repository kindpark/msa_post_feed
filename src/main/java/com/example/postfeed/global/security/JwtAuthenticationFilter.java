package com.example.postfeed.global.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
// AI 참고했는데, 추후 어떤 역할을 하는지 공부하기
@RequiredArgsConstructor
public class JwtAuthenticationFilter extends OncePerRequestFilter {
    private final JwtUtil jwtUtil;
    private final StringRedisTemplate redisTemplate;
    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain)
            throws ServletException, IOException {
            String token = null;

            // 요청에서 user_token 쿠키 찾기
            if(request.getCookies() != null){
                for(Cookie cookie : request.getCookies()){
                    if("user_token".equals(cookie.getName())){
                        token = cookie.getValue();
                        break;
                    }
                }
            }

            // 토큰 검증 및 securitycontext에 인증 정보 등록
            JwtUtil.AccessToken accessToken = token == null ? null : jwtUtil.parse(token).orElse(null);
            if (accessToken != null){
                Long userId = accessToken.userId();
                // 비번 변경 등으로 user-service 가 버전을 올렸으면 옛 토큰. 인증 안 세우고 넘기면 EntryPoint 가 401
                if (!isCurrentVersion(accessToken)) {
                    filterChain.doFilter(request, response);
                    return;
                }
                String role = accessToken.role();

                String authoritiyCode = role.startsWith("ROLE_") ? role : "ROLE_" + role;
                List<SimpleGrantedAuthority> authorities = Collections.singletonList(new SimpleGrantedAuthority(authoritiyCode));

                // Principal 위치에 유저 PK(Id) 또는 커스텀 유저 객체를 세팅.
                UsernamePasswordAuthenticationToken authentication =
                        new UsernamePasswordAuthenticationToken(userId, null, authorities);

                SecurityContextHolder.getContext().setAuthentication(authentication);
            }
            filterChain.doFilter(request, response);
    }

    // 버전 키는 user-service 가 쓴다 (TokenVersionStore). 이 서비스는 읽기만 한다
    private static final String VERSION_PREFIX = "TV:";

    // fail-open: Redis 를 못 읽으면 통과시킨다. 무효화는 비번 변경 직후 최대 15분 구멍을 막는 보조 장치라서,
    // Redis 장애 하나로 이 서비스 전체가 401 이 되는 것보다 낫다. 서명·만료 검증은 이미 통과한 토큰이다
    private boolean isCurrentVersion(JwtUtil.AccessToken accessToken) {
        try {
            String v = redisTemplate.opsForValue().get(VERSION_PREFIX + accessToken.userId());
            long current = v == null ? 0L : Long.parseLong(v);
            return accessToken.version() >= current;
        } catch (DataAccessException e) {
            logger.warn("token version check skipped: redis unavailable", e);
            return true;
        }
    }
}
