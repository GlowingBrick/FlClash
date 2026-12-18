import 'package:fl_clash/common/common.dart';
import 'package:flutter/services.dart';

class PersistentStatus {
  const PersistentStatus({
    required this.ok,
    required this.enabled,
    required this.coreAlive,
    required this.controllerOk,
    required this.corePid,
    required this.rulesActive,
    required this.activeUids,
    this.error,
  });

  factory PersistentStatus.fromMap(Map<dynamic, dynamic> map) {
    final uids = (map['activeUids'] as List<dynamic>? ?? const [])
        .whereType<num>()
        .map((e) => e.toInt())
        .toList();
    return PersistentStatus(
      ok: map['ok'] as bool? ?? false,
      enabled: map['enabled'] as bool? ?? false,
      coreAlive: map['coreAlive'] as bool? ?? false,
      controllerOk: map['controllerOk'] as bool? ?? false,
      corePid: (map['corePid'] as num?)?.toInt(),
      rulesActive: map['rulesActive'] as bool? ?? false,
      activeUids: uids,
      error: map['error'] as String?,
    );
  }

  static const empty = PersistentStatus(
    ok: false,
    enabled: false,
    coreAlive: false,
    controllerOk: false,
    corePid: null,
    rulesActive: false,
    activeUids: [],
  );

  final bool ok;
  final bool enabled;
  final bool coreAlive;
  final bool controllerOk;
  final int? corePid;
  final bool rulesActive;
  final List<int> activeUids;
  final String? error;
}

class PersistentProxyPlugin {
  factory PersistentProxyPlugin() => _instance;

  PersistentProxyPlugin._internal()
    : _channel = const MethodChannel('$packageName/persistent');

  static final PersistentProxyPlugin _instance =
      PersistentProxyPlugin._internal();

  final MethodChannel _channel;

  Future<bool> checkRoot() async {
    if (!system.isAndroid) {
      return false;
    }
    return await _channel.invokeMethod<bool>('checkRoot') ?? false;
  }

  Future<PersistentStatus> status() async {
    if (!system.isAndroid) {
      return PersistentStatus.empty;
    }
    final res = await _channel.invokeMapMethod<dynamic, dynamic>('status');
    return res == null
        ? PersistentStatus.empty
        : PersistentStatus.fromMap(res);
  }

  Future<PersistentStatus> enable({
    required String configYaml,
    required List<String> packages,
    required bool blockQuic,
    required bool blockIpv6,
    required String secret,
  }) async {
    final res = await _channel.invokeMapMethod<dynamic, dynamic>('enable', {
      'configYaml': configYaml,
      'packages': packages,
      'blockQuic': blockQuic,
      'blockIpv6': blockIpv6,
      'secret': secret,
    });
    return res == null
        ? PersistentStatus.empty
        : PersistentStatus.fromMap(res);
  }

  Future<PersistentStatus> reloadPackages({
    required List<String> packages,
    required bool blockQuic,
    required bool blockIpv6,
  }) async {
    final res = await _channel.invokeMapMethod<dynamic, dynamic>(
      'reloadPackages',
      {
        'packages': packages,
        'blockQuic': blockQuic,
        'blockIpv6': blockIpv6,
      },
    );
    return res == null
        ? PersistentStatus.empty
        : PersistentStatus.fromMap(res);
  }

  Future<PersistentStatus> disable() async {
    final res = await _channel.invokeMapMethod<dynamic, dynamic>('disable');
    return res == null
        ? PersistentStatus.empty
        : PersistentStatus.fromMap(res);
  }

  Future<PersistentStatus> forceClean() async {
    final res = await _channel.invokeMapMethod<dynamic, dynamic>('forceClean');
    return res == null
        ? PersistentStatus.empty
        : PersistentStatus.fromMap(res);
  }

  Future<PersistentStatus> reconcile({String? configYaml}) async {
    if (!system.isAndroid) {
      return PersistentStatus.empty;
    }
    final res = await _channel.invokeMapMethod<dynamic, dynamic>('reconcile', {
      'configYaml': configYaml,
    });
    return res == null
        ? PersistentStatus.empty
        : PersistentStatus.fromMap(res);
  }
}

final persistentProxy = system.isAndroid ? PersistentProxyPlugin() : null;
