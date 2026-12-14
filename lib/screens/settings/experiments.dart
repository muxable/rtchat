import 'package:flutter/material.dart';
import 'package:provider/provider.dart';
import 'package:rtchat/models/stream_preview.dart';

class ExperimentsScreen extends StatelessWidget {
  const ExperimentsScreen({super.key});

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('Experiments')),
      body: ListView(
        children: [
          Consumer<StreamPreviewModel>(
            builder: (context, streamModel, child) {
              return SwitchListTile.adaptive(
                title: const Text('Native player'),
                subtitle: const Text('Enable experimental native player'),
                value: streamModel.useNativePlayer,
                onChanged: (bool enabled) {
                  streamModel.useNativePlayer = enabled;
                },
              );
            },
          ),
        ],
      ),
    );
  }
}
