package br.com.stringtracker.dto;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import jakarta.validation.ReportAsSingleViolation;
import jakarta.validation.constraints.Pattern;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Texto sem quebras de linha nem outros caracteres de controle: nomes que vão para e-mails e notificações. */
@Pattern(regexp = "[^\\p{Cc}\\u2028\\u2029]*")
@ReportAsSingleViolation
@Constraint(validatedBy = {})
@Target({ElementType.FIELD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT})
@Retention(RetentionPolicy.RUNTIME)
public @interface SingleLine {

    String message() default "deve ter uma linha só";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
