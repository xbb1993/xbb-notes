#!/bin/bash
# 专题 5 实验（Kafka 4.4.0 单节点；single.sh 已默认开启 JMX 端口 9999）
K=${K:-/opt/kx/kafka_2.13-4.4.0}
# 1) 空闲消费者的拉取耗时拆解
$K/bin/kafka-topics.sh --bootstrap-server localhost:9092 --create --topic t5idle --partitions 1
timeout 25 $K/bin/kafka-console-consumer.sh --bootstrap-server localhost:9092 --topic t5idle --group g5idle >/dev/null &
sleep 22
for m in TotalTimeMs RequestQueueTimeMs LocalTimeMs RemoteTimeMs ResponseQueueTimeMs ResponseSendTimeMs; do
  echo -n "$m: "; ./jmx.sh "kafka.network:type=RequestMetrics,name=$m,request=FetchConsumer" '50thPercentile,Count,Mean' | tail -1
done; wait

# 2) IO 线程 8 个与 1 个对比（主题 gzip、生产者不压缩，迫使 broker 重新压缩）
load() {  # load 标签 ；读取写入请求耗时拆解与 IO 线程空闲率
  ./single.sh stop; ./single.sh start
  T=t5load$(date +%s)
  $K/bin/kafka-topics.sh --bootstrap-server localhost:9092 --create --topic $T --partitions 6 --config compression.type=gzip
  for i in 1 2 3; do $K/bin/kafka-producer-perf-test.sh --topic $T --num-records 400000 --record-size 200 --throughput -1 \
      --producer-props bootstrap.servers=localhost:9092 acks=1 linger.ms=0 | tail -1 & done
  sleep 3
  c1=$(./jmx.sh 'kafka.server:type=KafkaRequestHandlerPool,name=RequestHandlerAvgIdlePercent' 'Count' | tail -1); sleep 5
  c2=$(./jmx.sh 'kafka.server:type=KafkaRequestHandlerPool,name=RequestHandlerAvgIdlePercent' 'Count' | tail -1)
  wait
  echo "== $1"
  python3 -c "t1,v1='$c1'.split(',');t2,v2='$c2'.split(',');print('IO 线程空闲率',round((float(v2)-float(v1))/((int(t2)-int(t1))*1e6),3))"
  for m in TotalTimeMs RequestQueueTimeMs LocalTimeMs; do echo -n "Produce $m: "; ./jmx.sh "kafka.network:type=RequestMetrics,name=$m,request=Produce" 'Mean' | tail -1; done
}
EXTRA="num.io.threads=8" load "io=8"; EXTRA="num.io.threads=1" load "io=1"
./single.sh stop; ./single.sh start

# 3) 明文拉取时的 sendfile（需要专题 3 的 t3kill 主题）
PID=$(pgrep -f 'kafka.Kafka'); timeout 40 strace -f -qq -e trace=sendfile,write,writev -p $PID -o /tmp/sf.txt &
sleep 2; timeout 30 $K/bin/kafka-console-consumer.sh --bootstrap-server localhost:9092 --topic t3kill --from-beginning --max-messages 200000 --group g5sf >/dev/null
wait; echo "明文 sendfile 次数: $(grep -c 'sendfile(' /tmp/sf.txt)"

# 4) TLS 监听器对照：自签证书，口令每次随机生成
mkdir -p /opt/kdata/tls && rm -f /opt/kdata/tls/* && P=$(python3 -c "import secrets;print(secrets.token_hex(8))")
keytool -genkeypair -alias b -keyalg RSA -keysize 2048 -validity 7 -dname CN=localhost -keystore /opt/kdata/tls/ks.p12 -storetype PKCS12 -storepass $P -keypass $P
keytool -exportcert -alias b -keystore /opt/kdata/tls/ks.p12 -storepass $P -file /opt/kdata/tls/b.crt
keytool -importcert -noprompt -alias b -file /opt/kdata/tls/b.crt -keystore /opt/kdata/tls/ts.p12 -storetype PKCS12 -storepass $P
./single.sh stop
EXTRA="listeners=PLAINTEXT://:9092,CONTROLLER://:9093,SSL://:9094 advertised.listeners=PLAINTEXT://localhost:9092,CONTROLLER://localhost:9093,SSL://localhost:9094 ssl.keystore.type=PKCS12 ssl.keystore.location=/opt/kdata/tls/ks.p12 ssl.keystore.password=$P ssl.key.password=$P" ./single.sh start
printf 'security.protocol=SSL\nssl.truststore.type=PKCS12\nssl.truststore.location=/opt/kdata/tls/ts.p12\nssl.truststore.password=%s\nssl.endpoint.identification.algorithm=\n' $P > /opt/kdata/tls/client.properties
PID=$(pgrep -f 'kafka.Kafka'); timeout 45 strace -f -qq -e trace=sendfile,write,writev -p $PID -o /tmp/sf2.txt &
sleep 2; timeout 35 $K/bin/kafka-console-consumer.sh --bootstrap-server localhost:9094 --consumer.config /opt/kdata/tls/client.properties \
  --topic t3kill --from-beginning --max-messages 200000 --group g5tls >/dev/null
wait; echo "TLS sendfile 次数: $(grep -c 'sendfile(' /tmp/sf2.txt)"
