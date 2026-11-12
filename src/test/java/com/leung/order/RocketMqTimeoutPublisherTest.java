package com.leung.order;

import cn.hutool.json.JSONUtil;
import com.leung.config.OrderOutboxProperties;
import com.leung.dto.mq.OrderTimeoutCheckMessage;
import com.leung.entity.OrderOutbox;
import com.leung.mq.RocketMqTimeoutPublisher;
import org.apache.rocketmq.client.apis.message.Message;
import org.apache.rocketmq.client.apis.message.MessageId;
import org.apache.rocketmq.client.apis.producer.Producer;
import org.apache.rocketmq.client.apis.producer.SendReceipt;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.time.ZoneId;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class RocketMqTimeoutPublisherTest {
    @Test void sdkMessageKeepsOriginalDeliveryTimestampEvenIfAlreadyExpired() throws Exception {
        OrderOutboxProperties props = new OrderOutboxProperties();
        RocketMqTimeoutPublisher sender = new RocketMqTimeoutPublisher(props);
        Producer producer = mock(Producer.class);
        SendReceipt receipt = mock(SendReceipt.class);
        MessageId messageId = mock(MessageId.class);
        when(messageId.toString()).thenReturn("confirmed-id");
        when(receipt.getMessageId()).thenReturn(messageId);
        when(producer.send(any())).thenReturn(receipt);
        ReflectionTestUtils.setField(sender, "producer", producer);
        OrderOutbox event = OrderOutboxRelayTest.event(101);
        event.setDeliverAt(LocalDateTime.now(ZoneId.of("Asia/Shanghai")).withNano(0).minusMinutes(5));
        long expected = event.getDeliverAt().atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
        event.setPayload(JSONUtil.toJsonStr(new OrderTimeoutCheckMessage(event.getEventId(), "101", expected)));
        assertEquals("confirmed-id", sender.send(event));
        ArgumentCaptor<Message> sent = ArgumentCaptor.forClass(Message.class);
        verify(producer).send(sent.capture());
        assertEquals(Long.valueOf(expected), sent.getValue().getDeliveryTimestamp().get());
        assertEquals(props.getTopic(), sent.getValue().getTopic());
        assertTrue(sent.getValue().getKeys().contains(event.getEventId()));
        sender.close(); verify(producer).close();
    }

    @Test void identityMismatchAndUnsupportedFutureTimestampAreRejected() {
        RocketMqTimeoutPublisher sender = new RocketMqTimeoutPublisher(new OrderOutboxProperties());
        OrderOutbox event = OrderOutboxRelayTest.event(101);
        event.setPayload("{}");
        assertThrows(IllegalArgumentException.class, () -> sender.validate(event));
        event.setDeliverAt(LocalDateTime.now(ZoneId.of("Asia/Shanghai")).withNano(0).plusHours(25));
        long future = event.getDeliverAt().atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
        event.setPayload(JSONUtil.toJsonStr(new OrderTimeoutCheckMessage(event.getEventId(), "101", future)));
        assertThrows(IllegalArgumentException.class, () -> sender.validate(event));
    }
}
