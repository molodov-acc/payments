package com.fintech.payments.transfer.mapper;

import com.fintech.payments.transfer.domain.Transfer;
import com.fintech.payments.transfer.dto.TransferResponse;
import org.mapstruct.Mapper;
import org.mapstruct.MappingConstants;

@Mapper(componentModel = MappingConstants.ComponentModel.SPRING)
public interface TransferMapper {

	TransferResponse toResponse(Transfer transfer);
}
