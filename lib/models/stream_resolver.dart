import 'package:rtchat/models/channels.dart';
import 'package:rtchat/models/twitch_gql_api.dart';
import 'package:flutter/foundation.dart';

class StreamResolver {
  StreamResolver({TwitchGqlApi? twitchGqlApi})
    : _twitchGqlApi = twitchGqlApi ?? TwitchGqlApi();

  final TwitchGqlApi _twitchGqlApi;

  Future<String?> resolve(Channel channel) async {
    switch (channel.provider) {
      case Providers.twitch:
        return _resolveTwitch(channel);

      case Providers.kick:
        return _resolveKick(channel);

      default:
        return null;
    }
  }

  /// Resolves a Twitch channel into its native HLS stream URL.
  ///
  /// Fetches a playback access token using Twitch GQL and builds
  /// the Usher HLS playlist URL required by the native player.
  Future<String?> _resolveTwitch(Channel channel) async {
    debugPrint('Twitch channel identifier: ${channel.channelId}');
    debugPrint('Twitch channel display name: ${channel.displayName}');
    try {
      final token = await _twitchGqlApi.getPlaybackAccessToken(
        login: channel.channelId,
      );

      return _twitchGqlApi.buildHlsUrl(login: channel.channelId, token: token);
    // } catch (e) {
    //   return null;
    // }
    } catch (e, st) {
  debugPrint('Twitch stream resolution failed: $e');
  debugPrintStack(stackTrace: st);
  return null;
}
  }

  /// Resolves a Kick channel into its native HLS stream URL.
  ///
  /// Kick stream resolution will go here.
  Future<String?> _resolveKick(Channel channel) async {
    // Kick stream resolution will go here.
    return null;
  }

  /// Releases resources used by the stream resolver.
  void dispose() {
    _twitchGqlApi.dispose();
  }
}
