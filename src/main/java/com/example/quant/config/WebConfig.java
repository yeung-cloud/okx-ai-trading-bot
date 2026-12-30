package com.example.quant.config;

import com.example.quant.auth.AuthInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebConfig implements WebMvcConfigurer {
    private final AuthInterceptor authInterceptor;

    private final TerminalEnvironment environment;

    public WebConfig(AuthInterceptor authInterceptor, TerminalEnvironment environment) {
        this.environment = environment;
        this.authInterceptor = authInterceptor;
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/api/**")
                .allowedOriginPatterns(
                        "http://localhost:[*]",
                        "http://127.0.0.1:[*]",
                        "http://192.168.*:[*]",
                        "http://10.*:[*]",
                        "http://172.*:[*]"
                )
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .exposedHeaders(TerminalEnvironment.HEADER)
                .allowedHeaders("*");
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(environment).addPathPatterns("/api/quant/**", "/api/trading-agents/**", "/api/agent/**");
        registry.addInterceptor(authInterceptor).addPathPatterns("/api/quant/**", "/api/trading-agents/**", "/api/agent/**");
    }
}
