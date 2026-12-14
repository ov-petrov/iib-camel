package ru.petrovov.iib_camel.connect.mq;

import com.ibm.eventstreams.connect.mqsource.builders.BaseRecordBuilder;
import com.ibm.eventstreams.connect.mqsource.builders.RecordBuilderException;
import com.ibm.msg.client.jms.JmsConstants;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaAndValue;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;

import javax.jms.JMSContext;
import javax.jms.JMSException;
import javax.jms.Message;
import javax.jms.TextMessage;
import java.util.HexFormat;
import java.util.List;

public final class SoapEnvelopeRecordBuilder extends BaseRecordBuilder {
    private static final String NAMESPACE = "ru.petrovov.iib_camel.connect.mq";
    private static final String ID = "id";
    private static final String HEADERS = "headers";
    private static final String PAYLOAD = "payload";
    private static final String NAME = "name";
    private static final String VALUE = "value";
    private static final int MQMD_ID_BYTES = 24;

    private static final Schema HEADER_SCHEMA = SchemaBuilder.struct()
            .name(NAMESPACE + ".MqHeader")
            .field(NAME, Schema.STRING_SCHEMA)
            .field(VALUE, Schema.STRING_SCHEMA)
            .build();

    private static final Schema ENVELOPE_SCHEMA = SchemaBuilder.struct()
            .name(NAMESPACE + ".MqSoapEnvelope")
            .field(ID, Schema.STRING_SCHEMA)
            .field(HEADERS, SchemaBuilder.array(HEADER_SCHEMA).build())
            .field(PAYLOAD, Schema.STRING_SCHEMA)
            .build();

    @Override
    public SchemaAndValue getValue(JMSContext context, String topic, boolean messageBodyJms, Message message)
            throws JMSException {
        if (!messageBodyJms || !(message instanceof TextMessage textMessage)) {
            throw new RecordBuilderException("Expected a JMS TextMessage with mq.message.body.jms=true");
        }
        String id = textMessage.getJMSMessageID();
        if (id == null || id.isBlank()) {
            throw new RecordBuilderException("Missing JMSMessageID");
        }
        String payload = textMessage.getText();
        if (payload == null) {
            throw new RecordBuilderException("Missing TextMessage body");
        }

        String correlId = mqmdId(message, JmsConstants.JMS_IBM_MQMD_CORRELID);
        String msgId = mqmdId(message, JmsConstants.JMS_IBM_MQMD_MSGID);
        String replyToQ = requiredProperty(message, JmsConstants.JMS_IBM_MQMD_REPLYTOQ, String.class);
        Integer ccsid = requiredProperty(message, JmsConstants.JMS_IBM_MQMD_CODEDCHARSETID, Integer.class);
        List<Struct> headers = List.of(
                header("CorrelId", correlId),
                header("ReplyToQ", replyToQ.stripTrailing()),
                header("CodedCharSetId", ccsid.toString()),
                header("MsgId", msgId)
        );
        Struct value = new Struct(ENVELOPE_SCHEMA).put(ID, id).put(HEADERS, headers).put(PAYLOAD, payload);
        return new SchemaAndValue(ENVELOPE_SCHEMA, value);
    }

    private static String mqmdId(Message message, String property) throws JMSException {
        byte[] bytes = requiredProperty(message, property, byte[].class);
        if (bytes.length != MQMD_ID_BYTES) {
            throw new RecordBuilderException(property + " must be " + MQMD_ID_BYTES + " bytes");
        }
        return HexFormat.of().formatHex(bytes);
    }

    private static <T> T requiredProperty(Message message, String property, Class<T> type) throws JMSException {
        Object value = message.getObjectProperty(property);
        if (!type.isInstance(value)) {
            throw new RecordBuilderException("Missing or invalid MQMD property " + property);
        }
        return type.cast(value);
    }

    private static Struct header(String name, String value) {
        return new Struct(HEADER_SCHEMA).put(NAME, name).put(VALUE, value);
    }
}
