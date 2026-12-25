package br.com.economize.config;

import com.fasterxml.jackson.core.TreeNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.http.codec.CodecCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.ResolvableType;
import org.springframework.http.codec.CodecConfigurer;
import org.springframework.http.codec.json.Jackson2JsonDecoder;
import org.springframework.util.MimeType;

/**
 * As fontes de cotação leem a resposta como {@code JsonNode} do Jackson 2, tipo
 * que o decodificador padrão (Jackson 3) não sabe montar. Este atende só a esse
 * tipo; todo o resto do HTTP segue no Jackson 3.
 */
@Configuration
public class JsonTreeCodecConfig {

    @Bean
    CodecCustomizer jsonTreeCodec(ObjectMapper mapper) {
        return configurer -> register(configurer, mapper);
    }

    public static void register(CodecConfigurer configurer, ObjectMapper mapper) {
        configurer.customCodecs().registerWithDefaultConfig(new TreeDecoder(mapper));
    }

    @SuppressWarnings("removal")
    private static final class TreeDecoder extends Jackson2JsonDecoder {

        TreeDecoder(ObjectMapper mapper) {
            super(mapper);
        }

        @Override
        public boolean canDecode(ResolvableType type, MimeType mimeType) {
            return TreeNode.class.isAssignableFrom(type.toClass()) && super.canDecode(type, mimeType);
        }
    }
}
