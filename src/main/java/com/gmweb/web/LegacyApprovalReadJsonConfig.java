package com.gmweb.web;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.gmweb.security.LegacyApprovalReadRequestMatcher;
import java.lang.reflect.Type;
import java.util.List;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** The existing envelope is retained; only this route omits an absent error.fields. */
@Configuration
public class LegacyApprovalReadJsonConfig implements WebMvcConfigurer {
  abstract static class ErrorFieldsMixin {
    @JsonInclude(JsonInclude.Include.NON_NULL) abstract Object fields();
  }

  @Override public void extendMessageConverters(List<HttpMessageConverter<?>> converters) {
    for (HttpMessageConverter<?> converter : List.copyOf(converters)) {
      if (converter instanceof MappingJackson2HttpMessageConverter jackson) {
        var mapper = jackson.getObjectMapper().copy().addMixIn(ApiResponse.ApiError.class, ErrorFieldsMixin.class);
        converters.add(0, new MappingJackson2HttpMessageConverter(mapper) {
          @Override public boolean canWrite(Class<?> type, MediaType mediaType) {
            return applies(type) && super.canWrite(type, mediaType);
          }
          @Override public boolean canWrite(Type type, Class<?> valueType, MediaType mediaType) {
            return applies(valueType) && super.canWrite(type, valueType, mediaType);
          }
          private boolean applies(Class<?> type) {
            return type != null && ApiResponse.class.isAssignableFrom(type)
                && RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs
                && LegacyApprovalReadRequestMatcher.INSTANCE.matches(attrs.getRequest());
          }
        });
        break;
      }
    }
  }
}
