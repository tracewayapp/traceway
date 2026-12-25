package com.tracewayapp.traceway.validation;

import jakarta.validation.Constraint;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.Payload;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.Set;

/** The values a text or a number may have. */
@Constraint(validatedBy = OneOf.Validator.class)
@Target(ElementType.FIELD)
@Retention(RetentionPolicy.RUNTIME)
public @interface OneOf {
    String[] value();

    String message();

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};

    class Validator implements ConstraintValidator<OneOf, Object> {
        private Set<String> allowed;

        @Override
        public void initialize(OneOf choice) {
            allowed = Set.of(choice.value());
        }

        @Override
        public boolean isValid(Object value, ConstraintValidatorContext context) {
            return value == null || allowed.contains(value.toString());
        }
    }
}
