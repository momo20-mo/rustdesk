import 'dart:async';
import 'dart:convert';
import 'dart:typed_data';

import 'package:http/http.dart' as http;

/// A peer advertised by the sing-box Tailscale endpoint.
class TailnetPeer {
  final String name;
  final String address;
  final bool online;
  final bool isSelf;

  TailnetPeer({
    required this.name,
    required this.address,
    required this.online,
    required this.isSelf,
  });
}

/// Minimal gRPC-Web client for `SubscribeTailscaleStatus`.
///
/// sing-box serves the gRPC API on a random localhost port and the dashboard
/// reads peers from this stream. Only the few protobuf fields needed for the
/// device list are decoded here, so no generated protobuf code is required.
class TailnetApi {
  static const _method =
      '/daemon.StartedService/SubscribeTailscaleStatus';

  final void Function(List<TailnetPeer> peers, String? error, String status)
      onUpdate;

  http.Client? _client;
  StreamSubscription<List<int>>? _subscription;
  Timer? _retry;
  bool _stopped = false;
  int _apiPort = 13540;

  String get _host => 'http://127.0.0.1:$_apiPort';

  TailnetApi({required this.onUpdate});

  void setApiPort(int port) {
    if (port <= 0 || port == _apiPort) return;
    final wasStarted = !_stopped;
    if (wasStarted) stop();
    _apiPort = port;
    if (wasStarted) start();
  }

  void start() {
    _stopped = false;
    _connect();
  }

  void stop() {
    _stopped = true;
    _retry?.cancel();
    _retry = null;
    _subscription?.cancel();
    _subscription = null;
    _client?.close();
    _client = null;
  }

  Future<void> _connect() async {
    if (_stopped) return;
    final client = http.Client();
    _client = client;
    try {
      final request = http.StreamedRequest('POST', Uri.parse('$_host$_method'));
      request.headers['Content-Type'] = 'application/grpc-web+proto';
      request.headers['X-Grpc-Web'] = '1';
      request.headers['Accept'] = '*/*';
      request.sink.add(Uint8List(5));
      request.sink.close();
      final response = await client.send(request).timeout(const Duration(seconds: 5));
      if (response.statusCode != 200) {
        throw StateError('HTTP ${response.statusCode}');
      }
      final buffer = <int>[];
      _subscription = response.stream.listen(
        (chunk) {
          buffer.addAll(chunk);
          while (buffer.length >= 5) {
            final flag = buffer[0];
            final length = (buffer[1] << 24) |
                (buffer[2] << 16) |
                (buffer[3] << 8) |
                buffer[4];
            final total = 5 + length;
            if (buffer.length < total) break;
            final payload = Uint8List.fromList(buffer.sublist(5, total));
            buffer.removeRange(0, total);
            if (flag & 0x80 != 0) {
              final status = _grpcStatus(payload);
              if (status.isNotEmpty && status != '0') {
                onUpdate(const [], 'gRPC status $status', '');
              }
              continue;
            }
            onUpdate(_parsePeers(payload), null, _parseOverallStatus(payload));
          }
        },
        onError: (Object error) => _scheduleRetry(error.toString()),
        onDone: () => _scheduleRetry(null),
        cancelOnError: true,
      );
    } catch (e) {
      client.close();
      if (_client == client) _client = null;
      _scheduleRetry(e.toString());
    }
  }

  void _scheduleRetry(String? error) {
    if (_stopped) return;
    _subscription?.cancel();
    _subscription = null;
    _client?.close();
    _client = null;
    if (error != null && error.isNotEmpty) {
      onUpdate(const [], error, '');
    }
    _retry?.cancel();
    _retry = Timer(const Duration(seconds: 3), _connect);
  }

  static String _grpcStatus(Uint8List payload) {
    final text = utf8.decode(payload, allowMalformed: true);
    for (final line in text.split('\r\n')) {
      if (line.toLowerCase().startsWith('grpc-status:')) {
        return line.substring(12).trim();
      }
    }
    return '';
  }
}

class _PbReader {
  final Uint8List data;
  int pos = 0;

  _PbReader(this.data);

  int? varint() {
    var result = 0;
    var shift = 0;
    while (pos < data.length && shift < 63) {
      final byte = data[pos++];
      result |= (byte & 0x7f) << shift;
      if (byte & 0x80 == 0) return result;
      shift += 7;
    }
    return null;
  }

  Uint8List? bytes() {
    final length = varint();
    if (length == null || length < 0 || pos + length > data.length) return null;
    final value = Uint8List.sublistView(data, pos, pos + length);
    pos += length;
    return value;
  }
}

Map<int, List<Object>> _decode(Uint8List data) {
  final reader = _PbReader(data);
  final fields = <int, List<Object>>{};
  while (reader.pos < data.length) {
    final tag = reader.varint();
    if (tag == null) break;
    final field = tag >> 3;
    final wire = tag & 7;
    if (field == 0) break;
    Object? value;
    if (wire == 0) {
      value = reader.varint();
    } else if (wire == 2) {
      value = reader.bytes();
    } else if (wire == 1 || wire == 5) {
      final size = wire == 1 ? 8 : 4;
      if (reader.pos + size > data.length) break;
      value = Uint8List.sublistView(data, reader.pos, reader.pos + size);
      reader.pos += size;
    } else {
      break;
    }
    if (value == null) break;
    fields.putIfAbsent(field, () => <Object>[]).add(value);
  }
  return fields;
}

String _string(Object value) =>
    utf8.decode(value as Uint8List, allowMalformed: true).trim();

Uint8List? _firstBytes(Map<int, List<Object>> fields, int field) {
  for (final value in fields[field] ?? const <Object>[]) {
    if (value is Uint8List) return value;
  }
  return null;
}

TailnetPeer? _parsePeer(
  Uint8List data, {
  required bool isSelf,
}) {
  final fields = _decode(data);
  final addresses = <String>[];
  for (final value in fields[4] ?? const <Object>[]) {
    if (value is Uint8List) addresses.add(_string(value));
  }
  if (addresses.isEmpty) return null;
  final address = addresses.firstWhere(
    (ip) => ip.startsWith('fd7a:115c:a1e0:'),
    orElse: () => addresses.firstWhere(
      (ip) => ip.contains(':'),
      orElse: () => addresses.first,
    ),
  );
  var name = '';
  final dnsName = _firstBytes(fields, 2);
  if (dnsName != null) {
    name = _string(dnsName).split('.').first;
  }
  if (name.isEmpty) {
    final hostName = _firstBytes(fields, 1);
    if (hostName != null) name = _string(hostName);
  }
  if (!name.startsWith('rustdesk-')) return null;
  var online = false;
  for (final value in fields[5] ?? const <Object>[]) {
    if (value is int && value != 0) online = true;
  }
  return TailnetPeer(
    name: name,
    address: address,
    online: online,
    isSelf: isSelf,
  );
}

String _parseOverallStatus(Uint8List data) {
  final update = _decode(data);
  for (final value in update[1] ?? const <Object>[]) {
    if (value is! Uint8List) continue;
    final endpoint = _decode(value);
    final stateText = _firstBytes(endpoint, 3);
    final backendState = _firstBytes(endpoint, 2);
    if (stateText != null && _string(stateText).isNotEmpty) {
      return _string(stateText);
    }
    if (backendState != null && _string(backendState).isNotEmpty) {
      return _string(backendState);
    }
  }
  return '';
}

List<TailnetPeer> _parsePeers(Uint8List data) {
  final update = _decode(data);
  final peers = <TailnetPeer>[];
  for (final value in update[1] ?? const <Object>[]) {
    if (value is! Uint8List) continue;
    final endpoint = _decode(value);
    final self = _firstBytes(endpoint, 7);
    if (self != null) {
      final peer = _parsePeer(self, isSelf: true);
      if (peer != null) peers.add(peer);
    }
    for (final groupValue in endpoint[8] ?? const <Object>[]) {
      if (groupValue is! Uint8List) continue;
      final group = _decode(groupValue);
      for (final peerValue in group[5] ?? const <Object>[]) {
        if (peerValue is! Uint8List) continue;
        final peer = _parsePeer(peerValue, isSelf: false);
        if (peer != null) peers.add(peer);
      }
    }
  }
  return peers;
}
