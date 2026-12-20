package io.github.dobrosav.bankaccountservice.mapper;

import org.mapstruct.Mapper;
import org.mapstruct.factory.Mappers;
import io.github.dobrosav.bankaccountservice.api.model.response.AccountResponseDTO;
import io.github.dobrosav.bankaccountservice.db.entity.Account;

@Mapper
public interface MapperDtoJpa {
    MapperDtoJpa INSTANCE = Mappers.getMapper(MapperDtoJpa.class);

    AccountResponseDTO mapToAccountResponseDTO(Account account);
}
