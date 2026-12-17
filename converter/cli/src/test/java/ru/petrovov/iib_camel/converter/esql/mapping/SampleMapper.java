package ru.petrovov.iib_camel.converter.esql.mapping;

import org.mapstruct.Mapper;
import org.mapstruct.Mapping;
import org.mapstruct.Named;
import org.mapstruct.ReportingPolicy;

@Mapper(unmappedTargetPolicy = ReportingPolicy.ERROR)
interface SampleMapper {

    @Mapping(target = "id", source = "code")
    @Mapping(target = "color", source = "mode", qualifiedByName = "chooseColor")
    @Mapping(target = "caption", source = "label")
    SoapMappingContractTest.Card map(SoapMappingContractTest.Sample sample);

    @Named("chooseColor")
    default String chooseColor(String mode) {
        return "DAY".equals(mode) ? "gold" : "blue";
    }
}
