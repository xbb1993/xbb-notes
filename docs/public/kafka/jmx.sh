#!/bin/bash
# 读一次 broker 的 JMX 指标：jmx.sh '对象名' '属性,属性'
${K:-/opt/kx/kafka_2.13-4.4.0}/bin/kafka-run-class.sh org.apache.kafka.tools.JmxTool --jmx-url service:jmx:rmi:///jndi/rmi://localhost:9999/jmxrmi --object-name "$1" --attributes "$2" --one-time true 2>&1 | grep -v -E "Trying to connect|Retrieved|SLF4J"
