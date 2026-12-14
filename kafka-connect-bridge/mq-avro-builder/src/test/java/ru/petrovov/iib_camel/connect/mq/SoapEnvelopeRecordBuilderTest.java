package ru.petrovov.iib_camel.connect.mq;

import com.ibm.eventstreams.connect.mqsource.builders.RecordBuilderException;
import com.ibm.msg.client.jms.JmsConstants;
import org.apache.kafka.connect.data.Struct;
import org.junit.jupiter.api.Test;

import javax.jms.BytesMessage;
import javax.jms.JMSException;
import javax.jms.TextMessage;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SoapEnvelopeRecordBuilderTest {
    private static final String MSG_ID = "000102030405060708090a0b0c0d0e0f10111213141516ff";
    private static final String ID = "ID:" + MSG_ID;
    private static final String CORREL_ID = "000102030405060708090a0b0c0d0e0f1011121314151617";
    private static final String TOPIC = "bridge.from.ibm-mq.avro";
    private static final String SOAP = "<soap:Envelope xmlns:soap=\"http://schemas.xmlsoap.org/soap/envelope/\">\r\n"
            + "<soap:Body>Проверка &amp; тест</soap:Body>\r\n</soap:Envelope>";

    private final SoapEnvelopeRecordBuilder builder = new SoapEnvelopeRecordBuilder();

    @Test
    void mapsMqmdAndPreservesSoapText() throws JMSException {
        TextMessage message = textMessage();

        var record = builder.getValue(null, TOPIC, true, message);
        Struct envelope = (Struct) record.value();

        assertEquals("ru.petrovov.iib_camel.connect.mq.MqSoapEnvelope", record.schema().name());
        assertEquals(ID, envelope.getString("id"));
        assertEquals(SOAP, envelope.getString("payload"));
        assertEquals(List.of(
                List.of("CorrelId", CORREL_ID),
                List.of("ReplyToQ", "BRIDGE.REPLY"),
                List.of("CodedCharSetId", "1208"),
                List.of("MsgId", MSG_ID)
        ), envelope.<Struct>getArray("headers").stream()
                .map(header -> List.of(header.getString("name"), header.getString("value")))
                .toList());
    }

    @Test
    void supportsDefaultMqmdCorrelationIdAndReplyQueue() throws JMSException {
        TextMessage message = textMessage();
        when(message.getObjectProperty(JmsConstants.JMS_IBM_MQMD_CORRELID)).thenReturn(new byte[24]);
        when(message.getObjectProperty(JmsConstants.JMS_IBM_MQMD_REPLYTOQ)).thenReturn("    ");

        Struct envelope = (Struct) builder.getValue(null, TOPIC, true, message).value();
        List<Struct> headers = envelope.getArray("headers");

        assertEquals("0".repeat(48), headers.get(0).getString("value"));
        assertEquals("", headers.get(1).getString("value"));
    }

    @Test
    void rejectsBytesMessagesAndNonJmsMode() {
        assertThrows(RecordBuilderException.class, () -> builder.getValue(null, TOPIC, true, mock(BytesMessage.class)));
        assertThrows(RecordBuilderException.class, () -> builder.getValue(null, TOPIC, false, mock(TextMessage.class)));
    }

    @Test
    void rejectsMissingMqmdMetadataAndMalformedCorrelationId() throws JMSException {
        TextMessage message = textMessage();
        when(message.getObjectProperty(JmsConstants.JMS_IBM_MQMD_CODEDCHARSETID)).thenReturn(null);
        assertThrows(RecordBuilderException.class, () -> builder.getValue(null, TOPIC, true, message));

        TextMessage malformed = textMessage();
        when(malformed.getObjectProperty(JmsConstants.JMS_IBM_MQMD_CORRELID)).thenReturn(new byte[23]);
        assertThrows(RecordBuilderException.class, () -> builder.getValue(null, TOPIC, true, malformed));
    }

    @Test
    void rejectsMissingAndMalformedMqmdMessageId() throws JMSException {
        TextMessage missing = textMessage();
        when(missing.getObjectProperty(JmsConstants.JMS_IBM_MQMD_MSGID)).thenReturn(null);
        assertThrows(RecordBuilderException.class, () -> builder.getValue(null, TOPIC, true, missing));

        TextMessage malformed = textMessage();
        when(malformed.getObjectProperty(JmsConstants.JMS_IBM_MQMD_MSGID)).thenReturn(new byte[23]);
        assertThrows(RecordBuilderException.class, () -> builder.getValue(null, TOPIC, true, malformed));
    }

    private static TextMessage textMessage() throws JMSException {
        TextMessage message = mock(TextMessage.class);
        when(message.getJMSMessageID()).thenReturn(ID);
        when(message.getText()).thenReturn(SOAP);
        when(message.getObjectProperty(JmsConstants.JMS_IBM_MQMD_CORRELID))
                .thenReturn(HexFormat.of().parseHex(CORREL_ID));
        when(message.getObjectProperty(JmsConstants.JMS_IBM_MQMD_MSGID)).thenReturn(HexFormat.of().parseHex(MSG_ID));
        when(message.getObjectProperty(JmsConstants.JMS_IBM_MQMD_REPLYTOQ)).thenReturn("BRIDGE.REPLY   ");
        when(message.getObjectProperty(JmsConstants.JMS_IBM_MQMD_CODEDCHARSETID)).thenReturn(1208);
        return message;
    }
}
