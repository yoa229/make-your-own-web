package com.loom.agent.client;

import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** 按协议挑选客户端。 */
@Component
public class ModelClientFactory {

    private final Map<ModelClient.Protocol, ModelClient> byProtocol =
            new EnumMap<>(ModelClient.Protocol.class);

    public ModelClientFactory(List<ModelClient> clients) {
        for (ModelClient client : clients) {
            byProtocol.put(client.protocol(), client);
        }
    }

    public ModelClient forProtocol(String protocol) {
        ModelClient client = byProtocol.get(ModelClient.Protocol.parse(protocol));
        if (client == null) {
            throw new BizException(ErrorCode.MODEL_UNKNOWN, "没有可用的模型客户端协议: " + protocol);
        }
        return client;
    }
}
