#!/usr/bin/env python3
"""速览 13：看清 AMQP 0-9-1 的帧
在 5699 端口开一个小代理，转发到 broker 的 5672，并逐帧打印双方的往来；
然后用 pika 经过代理做一遍：连接 → 开 channel → 开 confirm → 声明队列 → 发一条 100 B 消息 →
发一条 300 KB 消息 → 用 basic.get 取一条并确认 → 关闭。
用法：python3 t13.py            （broker 在本机 5672；本地 docker 映射 5672 即可）
"""
import socket, struct, sys, threading, time, warnings
warnings.filterwarnings('ignore')
import pika

UP = ('localhost', 5672)
PORT = 5699
NAMES = {
    (10, 10): 'connection.start', (10, 11): 'connection.start-ok', (10, 30): 'connection.tune',
    (10, 31): 'connection.tune-ok', (10, 40): 'connection.open', (10, 41): 'connection.open-ok',
    (10, 50): 'connection.close', (10, 51): 'connection.close-ok',
    (20, 10): 'channel.open', (20, 11): 'channel.open-ok', (20, 40): 'channel.close', (20, 41): 'channel.close-ok',
    (50, 10): 'queue.declare', (50, 11): 'queue.declare-ok', (50, 30): 'queue.purge', (50, 31): 'queue.purge-ok',
    (60, 40): 'basic.publish', (60, 70): 'basic.get', (60, 71): 'basic.get-ok', (60, 72): 'basic.get-empty',
    (60, 80): 'basic.ack', (60, 120): 'basic.nack', (85, 10): 'confirm.select', (85, 11): 'confirm.select-ok',
}
TYPES = {1: '方法帧', 2: '内容头帧', 3: '内容体帧', 8: '心跳帧'}
T0 = time.time()
lock = threading.Lock()


def describe(ftype, ch, payload):
    if ftype == 1:
        cid, mid = struct.unpack('>HH', payload[:4])
        name = NAMES.get((cid, mid), f'{cid}.{mid}')
        extra = ''
        if (cid, mid) == (60, 80):                       # basic.ack：delivery-tag(8) + multiple(1)
            tag, mult = struct.unpack('>QB', payload[4:13])
            extra = f'  delivery-tag={tag} multiple={bool(mult & 1)}'
        if (cid, mid) == (10, 30):                       # connection.tune：channel-max(2) frame-max(4) heartbeat(2)
            cm, fm, hb = struct.unpack('>HIH', payload[4:12])
            extra = f'  channel-max={cm} frame-max={fm} heartbeat={hb}'
        return f'{name}{extra}'
    if ftype == 2:
        cid, weight, body = struct.unpack('>HHQ', payload[:12])
        return f'body-size={body}'
    return ''


def pump(src, dst, who):
    buf = b''
    first = who == '客户端→broker'
    body = None                                         # [应收字节数, 各帧载荷大小]
    while True:
        try:
            data = src.recv(65536)
        except OSError:
            break
        if not data:
            break
        dst.sendall(data)
        buf += data
        if first and len(buf) >= 8:
            with lock:
                print(f'[{time.time()-T0:5.2f}s] {who}  协议头 {buf[:8]!r}')
            buf = buf[8:]
            first = False
        while len(buf) >= 7:
            ftype, ch, size = struct.unpack('>BHI', buf[:7])
            if len(buf) < 7 + size + 1:
                break
            payload = buf[7:7 + size]
            assert buf[7 + size] == 0xCE                # 每一帧都以 0xCE 结尾
            buf = buf[8 + size:]
            with lock:
                if ftype == 3:                          # 同一条消息的内容体帧合成一行
                    body[1].append(size)
                    if sum(body[1]) >= body[0]:
                        print(f'           {who}  内容体帧 ×{len(body[1])}  channel={ch}  各帧载荷 {body[1]} 字节')
                        body = None
                    continue
                if ftype == 2:
                    body = [struct.unpack('>HHQ', payload[:12])[2], []]
                print(f'[{time.time()-T0:5.2f}s] {who}  {TYPES.get(ftype, ftype)}  channel={ch}  {describe(ftype, ch, payload)}')
    for s in (src, dst):
        try:
            s.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass


def proxy():
    srv = socket.socket()
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(('localhost', PORT))
    srv.listen(1)
    c, _ = srv.accept()
    u = socket.create_connection(UP)
    threading.Thread(target=pump, args=(c, u, '客户端→broker'), daemon=True).start()
    threading.Thread(target=pump, args=(u, c, 'broker→客户端'), daemon=True).start()


threading.Thread(target=proxy, daemon=True).start()
time.sleep(0.3)
conn = pika.BlockingConnection(pika.ConnectionParameters('localhost', PORT, heartbeat=60))
ch = conn.channel()
ch.confirm_delivery()
ch.queue_declare('t13.frames', durable=True)
ch.queue_purge('t13.frames')
print('---- 发一条 100 B 的消息')
ch.basic_publish('', 't13.frames', b'x' * 100, pika.BasicProperties(delivery_mode=2))
print('---- 发一条 300 KB 的消息')
ch.basic_publish('', 't13.frames', b'y' * 300 * 1024, pika.BasicProperties(delivery_mode=2))
print('---- basic.get 取一条并确认')
m, p, b = ch.basic_get('t13.frames')
ch.basic_ack(m.delivery_tag)
time.sleep(0.2)
print('---- 关闭')
conn.close()
time.sleep(0.3)
