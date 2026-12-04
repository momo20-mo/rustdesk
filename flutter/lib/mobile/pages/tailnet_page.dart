import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_hbb/common.dart';
import 'package:flutter_hbb/common/tailnet_api.dart';
import 'package:flutter_hbb/consts.dart';
import 'package:flutter_hbb/mobile/pages/home_page.dart';
import 'package:flutter_hbb/models/platform_model.dart';
import 'package:get/get.dart';

const _directAccessPort = 21118;

class TailnetPage extends StatefulWidget implements PageShape {
  final bool hideSelf;

  const TailnetPage({Key? key, this.hideSelf = false}) : super(key: key);

  @override
  final String title = 'Tailnet';

  @override
  final Widget icon = const Icon(Icons.router);

  @override
  final List<Widget> appBarActions = const [];

  @override
  State<TailnetPage> createState() => _TailnetPageState();
}

class _TailnetPageState extends State<TailnetPage> {
  final peers = <TailnetPeer>[].obs;
  final error = ''.obs;
  final running = false.obs;
  final supported = true.obs;
  final hasKey = false.obs;
  final nativeError = ''.obs;
  final tailStatus = ''.obs;

  late final TailnetApi _api;
  Timer? _statusTimer;
  int _apiPort = 0;
  int _mixedPort = 0;

  @override
  void initState() {
    super.initState();
    _api = TailnetApi(onUpdate: (devices, message, status) {
      peers.value = devices.where((peer) => peer.online).toList();
      error.value = message ?? '';
      tailStatus.value = status;
    });
    _checkStatus();
    _statusTimer = Timer.periodic(const Duration(seconds: 2), (_) {
      if (mounted) _checkStatus();
    });
  }

  @override
  void dispose() {
    _statusTimer?.cancel();
    _api.stop();
    super.dispose();
  }

  Future<void> _checkStatus() async {
    hasKey.value = bind.mainGetOptionSync(key: kOptionTailnetKey).isNotEmpty;
    final status = await gFFI.invokeMethodWithResult<Map<dynamic, dynamic>>(
        AndroidChannel.kTailnetStatus);
    final isRunning = status?['running'] == true;
    supported.value = status?['supported'] == true;
    nativeError.value = (status?['error'] as String?) ?? '';
    final apiPort = status?['api_port'] as int? ?? 0;
    if (apiPort > 0 && apiPort != _apiPort) {
      _apiPort = apiPort;
      _api.setApiPort(apiPort);
    }
    _mixedPort = status?['mixed_port'] as int? ?? 0;
    if (isRunning != running.value) {
      running.value = isRunning;
      if (isRunning) {
        _api.start();
      } else {
        _api.stop();
        peers.clear();
      }
    }
  }

  Future<void> _connect(TailnetPeer peer) async {
    if (!peer.online) return;
    final host = peer.address.contains(':') && !peer.address.startsWith('[')
        ? '[${peer.address}]'
        : peer.address;
    if (!peer.address.toLowerCase().startsWith('fd7a:115c:a1e0:')) {
      await connect(context, '$host:$_directAccessPort');
      return;
    }
    if (_mixedPort <= 0) return;
    final socks = await bind.mainGetSocks();
    await bind.mainSetSocks(
        proxy: '127.0.0.1:$_mixedPort', username: '', password: '');
    gFFI.onClose = () => unawaited(_restoreSocks(socks));
    try {
      await connect(context, '$host:$_directAccessPort');
    } catch (_) {
      gFFI.onClose = null;
      await _restoreSocks(socks);
    }
  }

  Future<void> _restoreSocks(List<String> socks) async {
    await bind.mainSetSocks(
      proxy: socks.isNotEmpty ? socks[0] : '',
      username: socks.length > 1 ? socks[1] : '',
      password: socks.length > 2 ? socks[2] : '',
    );
  }

  @override
  Widget build(BuildContext context) {
    return Obx(() {
      if (!supported.value) {
        return const Center(child: Text('Tailnet requires an arm64 device'));
      }
      if (!running.value) {
        return Center(
            child: Padding(
          padding: const EdgeInsets.all(24),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              Text(
                hasKey.value
                    ? 'Tailnet is not running. Check the key and try again.'
                    : 'Set a Tailnet key in Settings to enable Tailnet.',
                textAlign: TextAlign.center,
              ),
              if (nativeError.value.isNotEmpty)
                Padding(
                  padding: const EdgeInsets.only(top: 12),
                  child: Text(nativeError.value,
                      textAlign: TextAlign.center,
                      style: const TextStyle(color: Colors.red)),
                ),
            ],
          ),
        ));
      }
      if (error.value.isNotEmpty) {
        return Center(
          child: Padding(
            padding: const EdgeInsets.all(24),
            child: Text('Tailnet API error: ${error.value}',
                textAlign: TextAlign.center),
          ),
        );
      }
      final visiblePeers = widget.hideSelf
          ? peers.where((peer) => !peer.isSelf).toList()
          : peers.toList();
      final hasPeers = visiblePeers.isNotEmpty;
      final selfCount = peers.where((peer) => peer.isSelf).length;
      return ListView.separated(
        itemCount: 1 + visiblePeers.length + (hasPeers ? 0 : 1),
        separatorBuilder: (_, index) {
          if (!widget.hideSelf &&
              hasPeers &&
              selfCount > 0 &&
              index == selfCount) {
            return const Padding(
              padding: EdgeInsets.symmetric(vertical: 8),
              child: Divider(thickness: 2),
            );
          }
          return const Divider(height: 1);
        },
        itemBuilder: (_, index) {
          if (index == 0) {
            final isRunning =
                tailStatus.value.trim().toLowerCase() == 'running';
            final color = isRunning ? Colors.green : Colors.red;
            return ListTile(
              leading: Container(
                width: 28,
                height: 28,
                decoration: BoxDecoration(
                  shape: BoxShape.circle,
                  color: color,
                  boxShadow: [
                    BoxShadow(color: color.withOpacity(0.6), blurRadius: 10),
                  ],
                ),
              ),
              title: const Text('Tailnet status'),
              subtitle: Text(
                  tailStatus.value.isEmpty ? 'Unknown' : tailStatus.value,
                  style: TextStyle(
                    color: color,
                    fontWeight: FontWeight.bold,
                  )),
            );
          }
          if (!hasPeers) {
            return const ListTile(title: Text('No Tailnet devices found'));
          }
          final peer = visiblePeers[index - 1];
          return ListTile(
            leading: Icon(peer.online ? Icons.cloud_done : Icons.cloud_off,
                color: peer.online ? Colors.green : Colors.grey),
            title: Text(peer.name),
            subtitle: Text(peer.address),
            trailing: peer.online
                ? const Icon(Icons.chevron_right)
                : const Text('Offline'),
            onTap: () => _connect(peer),
          );
        },
      );
    });
  }
}
