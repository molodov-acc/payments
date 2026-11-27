package com.fintech.payments.account.mapper;

import com.fintech.payments.account.domain.Account;
import com.fintech.payments.account.dto.AccountResponse;
import org.mapstruct.Mapper;
import org.mapstruct.MappingConstants;

@Mapper(componentModel = MappingConstants.ComponentModel.SPRING)
public interface AccountMapper {

	AccountResponse toResponse(Account account);
}
