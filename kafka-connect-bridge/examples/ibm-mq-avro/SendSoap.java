package ru.petrovov.iib_camel.connect.mq;

import com.ibm.msg.client.jms.JmsConnectionFactory;
import com.ibm.msg.client.jms.JmsConstants;
import com.ibm.msg.client.jms.JmsFactoryFactory;
import com.ibm.msg.client.jms.JmsQueue;
import com.ibm.msg.client.wmq.WMQConstants;

import javax.jms.Connection;
import javax.jms.MessageProducer;
import javax.jms.Session;
import javax.jms.TextMessage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;

public class SendSoap {
    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            throw new IllegalArgumentException("Usage: SendSoap <UTF-8 SOAP file>");
        }

        String host = required("MQ_HOST");
        int port = Integer.parseInt(required("MQ_PORT"));
        String queueManager = required("MQ_QUEUE_MANAGER");
        String channel = required("MQ_CHANNEL");
        String queueName = required("MQ_QUEUE");
        String replyQueueName = required("MQ_REPLY_QUEUE");
        String user = required("MQ_USER");
        String password = required("MQ_PASSWORD");
        String soap = Files.readString(Path.of(args[0]), StandardCharsets.UTF_8);

        JmsFactoryFactory factory = JmsFactoryFactory.getInstance(WMQConstants.WMQ_PROVIDER);
        JmsConnectionFactory connectionFactory = factory.createConnectionFactory();
        connectionFactory.setStringProperty(WMQConstants.WMQ_HOST_NAME, host);
        connectionFactory.setIntProperty(WMQConstants.WMQ_PORT, port);
        connectionFactory.setStringProperty(WMQConstants.WMQ_QUEUE_MANAGER, queueManager);
        connectionFactory.setStringProperty(WMQConstants.WMQ_CHANNEL, channel);
        connectionFactory.setIntProperty(WMQConstants.WMQ_CONNECTION_MODE, WMQConstants.WMQ_CM_CLIENT);
        connectionFactory.setIntProperty(WMQConstants.WMQ_CCSID, 1208);
        connectionFactory.setBooleanProperty(JmsConstants.USER_AUTHENTICATION_MQCSP, true);

        JmsQueue destination = factory.createQueue(queueName);
        destination.setIntProperty(WMQConstants.WMQ_TARGET_CLIENT, WMQConstants.WMQ_CLIENT_NONJMS_MQ);
        JmsQueue replyTo = factory.createQueue(replyQueueName);
        byte[] correlationId = HexFormat.of().parseHex("000102030405060708090a0b0c0d0e0f1011121314151617");

        try (Connection connection = connectionFactory.createConnection(user, password);
             Session session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE);
             MessageProducer producer = session.createProducer(destination)) {
            TextMessage message = session.createTextMessage(soap);
            message.setJMSCorrelationIDAsBytes(correlationId);
            message.setJMSReplyTo(replyTo);
            message.setIntProperty(JmsConstants.JMS_IBM_CHARACTER_SET, 1208);
            producer.send(message);
            String messageId = message.getJMSMessageID();
            if (messageId == null || !messageId.matches("ID:[0-9a-fA-F]{48}")) {
                throw new IllegalStateException("Expected IBM MQ JMSMessageID after send");
            }
            System.out.println(messageId);
        }
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must be set");
        }
        return value;
    }
}
