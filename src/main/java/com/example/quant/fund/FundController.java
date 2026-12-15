package com.example.quant.fund;

import com.example.quant.common.Result;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/quant/fund")
public class FundController {
    private final FundService service;
    private final ObjectReader configReader;

    public FundController(FundService service, ObjectMapper mapper) {
        this.service = service;
        this.configReader = mapper.readerFor(FundConfig.class)
                .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .with(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .without(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
    }

    @GetMapping("/config")
    public FundConfig config() {
        return service.config();
    }

    @PutMapping(value = "/config", consumes = "application/json")
    public FundConfig save(@RequestBody String body) {
        try {
            FundConfig requested = configReader.readValue(body);
            if (requested == null) throw new IllegalArgumentException("请填写基金参数");
            return service.save(requested);
        } catch (JsonProcessingException ex) {
            if (ex.getCause() instanceof IllegalArgumentException invalid) throw invalid;
            throw new IllegalArgumentException("基金参数格式错误，请核对版本、金额、百分比和整数杠杆");
        }
    }

    @GetMapping("/status")
    public FundService.Status status() {
        return service.status();
    }

    @PostMapping("/review")
    public FundService.Status review(@RequestParam("revision") long revision) {
        return service.requestReview(revision);
    }

    @ExceptionHandler(FundService.StaleRevision.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Result<Void> conflict(FundService.StaleRevision ex) {
        return Result.fail(ex.getMessage());
    }
}
