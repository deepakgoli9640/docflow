package com.cityhospital.billing.web;

import com.cityhospital.billing.bill.BillingException;
import org.springframework.http.HttpStatus;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;

/** Desk pages: a missing bill or broken rule shows a friendly page instead of a stack trace. */
@ControllerAdvice(assignableTypes = {DeskController.class, ReturnController.class, CashController.class})
public class ErrorAdvice {

    @ExceptionHandler(BillingException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    String notFound(BillingException e, Model model) {
        model.addAttribute("message", e.getMessage());
        return "problem";
    }
}
