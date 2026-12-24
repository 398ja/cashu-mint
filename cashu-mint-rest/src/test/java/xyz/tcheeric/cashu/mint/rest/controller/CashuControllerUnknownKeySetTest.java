package xyz.tcheeric.cashu.mint.rest.controller;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import xyz.tcheeric.cashu.common.Secret;
import xyz.tcheeric.cashu.common.nut00.CashuErrorCode;
import xyz.tcheeric.cashu.mint.proto.nut.NUT06;
import xyz.tcheeric.cashu.mint.proto.service.MintLoadService;
import xyz.tcheeric.cashu.mint.proto.service.MintVaultService;
import xyz.tcheeric.cashu.mint.proto.service.ProofVaultService;
import xyz.tcheeric.cashu.mint.proto.service.SignatureVaultService;

import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CashuControllerUnknownKeySetTest {

    // Returns 404 with keyset_not_known when the requested keyset does not exist.
    @Test
    void unknownKeysetReturns404WithKeysetNotKnown() throws Exception {
        MintLoadService mintLoadService = mock(MintLoadService.class);
        when(mintLoadService.keySets()).thenReturn(List.of());

        CashuController<Secret> controller = new CashuController<>(
                mock(NUT06.class),
                mintLoadService,
                mock(SignatureVaultService.class),
                null,
                mock(MintVaultService.class),
                mock(ProofVaultService.class));
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller).build();

        mockMvc.perform(get("/v1/keys/unknown-keyset"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(CashuErrorCode.keyset_not_known.getCode()));
    }
}
