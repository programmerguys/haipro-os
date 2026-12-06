<h1 align="center">Taku OS</h1>

<p align="center"><img src="docs/media/taku-os-banner.webp" alt="Taku OS — どの時代にも、その時代の OS がある" width="100%"></p>

<p align="center"><strong>AI時代に向けた、オープンソースのスマートフォン OS。</strong></p>

<p align="center">AI は OS の一部として動作します。端末上のエージェントは対応アプリをまたいでタスクを実行し、必要なアプリをオンデマンドで作成し、カメラやセンサー、バックグラウンドワークスペースを明示的な権限のもとで利用できます。</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache--2.0-blue.svg" alt="License: Apache-2.0"></a>
  <a href="https://github.com/Taku-OS/taku-os/releases/latest"><img src="https://img.shields.io/github/v/release/Taku-OS/taku-os?label=Latest%20Release" alt="Latest Release"></a>
  <a href="https://github.com/Taku-OS/taku-os/actions/workflows/ci.yml"><img src="https://github.com/Taku-OS/taku-os/actions/workflows/ci.yml/badge.svg" alt="CI"></a>
  <a href="https://discord.gg/NYK47Ngucm"><img src="https://img.shields.io/badge/Discord-Join%20Community-5865F2?logo=discord&logoColor=white" alt="Discord"></a>
  <a href="https://trendshift.io/repositories/374755"><img src="https://img.shields.io/badge/Trendshift-Trending-orange" alt="Trendshift"></a>
</p>

<p align="center"><a href="#はじめる">はじめる</a> · <a href="https://docs.taku.ai/os/">ドキュメント（英語）</a> · <a href="https://github.com/Taku-OS/taku-os/releases">リリース</a> · <a href="https://taku.ai">公式サイト</a> · <a href="https://discord.gg/NYK47Ngucm">Discord</a> · <a href="LICENSE">ライセンス</a></p>

<p align="center"><a href="README.md">English</a> | <a href="README.zh-CN.md">简体中文</a> | 日本語</p>

---

## Taku OS とは？

Taku OS は Android 17 をベースにしており、一般的な Android アプリが動作します。ご自身のモデル API キー（BYOK）を使うか、ChatGPT サブスクリプションでログインして端末上のエージェントを動かせます。

従来のスマホアシスタントは 1 つのアプリ内に閉じていますが、Taku OS のエージェントは OS レイヤーで動作し、標準 Android インターフェース、バックグラウンドディスプレイ、ハードウェアサービスを直接利用します。GUI で変更できるシステム設定は、同じデータソースを通じてエージェントからも操作できます。

このリポジトリは Taku OS のシステムコンポーネント、エージェント UI、SDK、プラグインホスト、ROM 統合ツール、技術ドキュメントを Apache-2.0 で公開しています。上流の AOSP/LineageOS ソースツリー全体、ホスト型サーバーサービス、Taku for Mac、ホスト型 Marketplace は別管理であり、このリポジトリには含まれません。

| 試し方 | 対応環境 | 入口 |
| --- | --- | --- |
| **実機（Pixel 9）** | Pixel 9（`tokay`）、Android 17 | [モバイル導入ガイド](https://docs.taku.ai/quickstart/mobile/)（英語） · [最新リリース](https://github.com/Taku-OS/taku-os/releases/latest) |
| **ARM64 エミュレーター** | Apple Silicon（M1+）または KVM 対応 ARM64 Linux | [ARM64 イメージ](https://github.com/Taku-OS/taku-os/releases/latest/download/TakuOS-emulator-arm64-images.tar.gz) · [エミュレーターガイド](https://docs.taku.ai/os/install/emulator/)（英語） |
| **Windows x86_64 エミュレーター** | Windows x86_64 プレビュー（一部 ARM64 専用モジュール除く） | [x86_64 プレビュー](https://github.com/Taku-OS/taku-os/releases/tag/emulator-x86_64-202612030738) |
| **ローカル SDK（30 秒）** | macOS / Linux / Windows（Node.js 22+） | [`docs/first-change.md`](docs/first-change.md)（英語） |

---

## はじめる

> [!WARNING]
> **開発プレビュー（Research Preview）：** Taku OS はテスト・開発向けの初期段階です。プレビューイメージはアンロック済みブートローダー向けの公開 AOSP 開発キー（`test-keys`）で署名された `userdebug` ビルドです。**インストール後にブートローダーを再ロック（`fastboot flashing lock`）しないでください**。信頼できない APK のサイドロードや、メイン端末・業務端末・バンキング端末での利用は避けてください。

### 試す方法を選ぶ

**Pixel 9（`tokay`）で試す**

パソコン、ブートローダーをアンロックした Pixel 9（`tokay`）、データ転送対応 USB ケーブルが必要です。他の Android 機種は未検証です。作業前にバックアップを取り、[対応状況](https://docs.taku.ai/os/capabilities/status/)（英語、または [docs/current-status.md](docs/current-status.md)）を確認してください。

[モバイル導入ガイド](https://docs.taku.ai/quickstart/mobile/)（英語） · [Pixel 9 最新リリース](https://github.com/Taku-OS/taku-os/releases/latest) · [Recovery パッケージ](https://github.com/Taku-OS/taku-os/releases/latest/download/TakuOS-tokay-recovery.zip) · [メタデータ（`latest.json`）](https://github.com/Taku-OS/taku-os/releases/latest/download/latest.json)

**エミュレーターで試す**

- **Apple Silicon Mac（M1+）または KVM 対応 ARM64 Linux：** [ARM64 エミュレーターイメージをダウンロード](https://github.com/Taku-OS/taku-os/releases/latest/download/TakuOS-emulator-arm64-images.tar.gz)（[SHA-256](https://github.com/Taku-OS/taku-os/releases/latest/download/TakuOS-emulator-arm64-images.tar.gz.sha256)）し、[エミュレーターガイド](https://docs.taku.ai/os/install/emulator/)（英語）を参照してください。
- **Windows x86_64（プレビュー）：** [Windows x86_64 エミュレータープレビュー](https://github.com/Taku-OS/taku-os/releases/tag/emulator-x86_64-202612030738)（注：GMS、IME、Audio Engine、端末上 Codex など ARM64 専用モジュールは省略されます。詳細は [image/emulator/README.md](image/emulator/README.md)、英語）。

**端末なしで 30 秒 SDK を試す**

```sh
git clone https://github.com/Taku-OS/taku-os.git && cd taku-os
node sdk/cli/taku.mjs call methods.list
```

*（シェルに `TAKU_OS_TRANSPORT` や `TAKU_OS_SERIAL` が設定済みの場合は解除するか、macOS/Linux で `env -u TAKU_OS_TRANSPORT -u TAKU_OS_SERIAL` を付けて実行してください。）*

### コーディングエージェントの案内でセットアップする

以下のプロンプトを Claude Code、Codex、または他のコーディングエージェントに貼り付けて進めてください。アンロックやフラッシュの手順は必ずコマンド内容を確認してから承認してください。

```text
https://github.com/Taku-OS/taku-os/blob/main/docs/agent-setup.md を読んで、スマートフォンまたはエミュレーターに Taku OS をセットアップしてください。
```

### モデル接続とカスタマイズ

起動後、ご自身の API キー（BYOK）または ChatGPT サブスクリプションでログインします。Google アプリと Play ストアは任意です。アンロック・変更済み端末では一部のサードパーティアプリが正常に動作しない場合があります。

次は [最初の SDK 変更](docs/first-change.md)（英語）、[Skill / MCP プラグインチュートリアル](https://docs.taku.ai/os/extensions/first-plugin/)（英語）、[システム God Mode プラグイン](docs/plugins/README.md)（英語）、または [ビルドガイド](docs/getting-started.md)（英語）へ進めます。

---

## 生成 UI とオンデバイスアプリ作成

欲しいものを伝えて、使えるものを残せます。以下は **Pixel 9 実機録画**の厳選デモです。コードの詳細は [docs/cases.md](docs/cases.md)（英語）を参照してください。

### 端末上でアプリを自動生成・インストール

メニューを撮影してアプリを頼むと、エージェントがコードを書いてコンパイル・インストールし、料理写真・栄養目安・食事記録付きの注文アプリを開きます。

https://github.com/user-attachments/assets/5259f48b-9422-4ec7-885e-80bacade1df6

<p align="center"><sub>Pixel 9 · 実機録画 · <code>main</code> にマージ済み（<a href="docs/cases.md#menu-scan-to-ordering-app">コード詳細</a>）</sub></p>

---

## ハードウェアとシステム設定への直接アクセス

Taku OS は明示的な権限のもとで、標準 Android インターフェース経由でハードウェアとシステム設定をエージェントに開放します（利用可能範囲は機種・ドライバー・権限に依存）：

- **メニューを探さずにシステム設定を変更：** GUI に公開されている設定は標準の `settings`、`cmd`、`content` インターフェース経由でエージェントからも操作できます（例：`content call --uri content://org.agentos.assistant.open-access --method workspaces/list --arg '{}'`）。詳細は [docs/agent-open-access.md](docs/agent-open-access.md)（英語）。
- **イメージ指定のカメラフィルター：** 撮りたい雰囲気を伝えると、撮影中にフィルターを調整します。
- **リアルタイム会話翻訳：** イヤホンで相手の言語の訳を聞き、スピーカーから翻訳した返答を再生します（[system/audio-engine](system/audio-engine/README.md)、英語）。
- **センサーと通信：** カメラ、マイク、Wi-Fi、Bluetooth、位置情報、モーションセンサーのインターフェースは [docs/raw-android-interfaces.en.md](docs/raw-android-interfaces.en.md)（英語）に整理されています。

---

## アプリ横断とプロアクティブ・エージェント

エージェントは 1 つのアプリに閉じず、バックグラウンド画面で複数アプリを操作し、保存済みコンテキストを適切なタイミングで呼び出します。

### バックグラウンド画面でのアプリ横断タスク

4 人の食事を依頼すると、普段通りスマートフォンを使っている間にバックグラウンドワークスペース上で WhatsApp 投票・予約・カレンダー登録・配車準備を進めます。

https://github.com/user-attachments/assets/2917a0b2-f791-42c5-bc9c-efa541d0e5e1

<p align="center"><sub>Pixel 9 · 実機録画 · <code>main</code> にマージ済み（<a href="docs/cases.md#group-dinner">コード詳細</a>）</sub></p>

---

### Notebook による場所連動リコール

投稿を Notebook に保存しておくと、あとで記載された場所の近くに来たときに元投稿を呼び戻して経路を案内します。

https://github.com/user-attachments/assets/38ebb70f-53e5-4d67-9aa1-c3a06513d6c3

<p align="center"><sub>Pixel 9 · 実機録画 · <code>main</code> にマージ済み（<a href="docs/cases.md#save-a-post-get-reminded-nearby">コード詳細</a>）</sub></p>

---

### バックグラウンド作業をリアルタイムで見守る

ファイルアップロードのアニメーションを頼むと、Notebook のモーション参考を呼び出し、見守れるバックグラウンド画面上で Figma プロトタイプを作成します。

https://github.com/user-attachments/assets/405f5043-d434-43f2-9cd4-7b5eeee0f415

<p align="center"><sub>Pixel 9 · 実機録画 · Notebook・モーションスキルは <code>main</code> にマージ済み · デスクトップブリッジはレビュー中：<a href="https://github.com/Taku-OS/taku-os/pull/75">#75</a>（<a href="docs/cases.md#saved-post-to-figma-prototype">コード詳細</a>）</sub></p>

---

### 音声と Live エントリー

- **下部音声バーをタップ**してそのまま話しかける。
- **サイドボタンを長押し**してどの画面からでも音声モードに入る。
- **Live を開始**してリアルタイムに会話しながらバックグラウンド作業を任せる。

<details>
<summary>その他のウェブデモ動画を見る（サンプルデータ 5 シーン）</summary>

インタラクティブなウェブデモ（サンプルデータ）の録画です（詳細は [docs/cases.md](docs/cases.md#what-taku-os-can-do-web-demo-recordings) と [docs.taku.ai/os/capabilities/cases/](https://docs.taku.ai/os/capabilities/cases/)、英語）：

- **ダイナミックホーム画面：** [playground-mood.mp4](docs/media/cases/playground-mood.mp4)
- **Feed の植物日記：** [playground-plant.mp4](docs/media/cases/playground-plant.mp4)
- **Feed 優先度調整（京都旅行）：** [playground-less.mp4](docs/media/cases/playground-less.mp4)
- **グループ食事予約フロー：** [playground-dinner.mp4](docs/media/cases/playground-dinner.mp4)
- **スクリーンショットから京都旅行パネル：** [playground-kyoto.mp4](docs/media/cases/playground-kyoto.mp4)

</details>

---

## アーキテクチャ

```mermaid
flowchart TD
    Surfaces["操作インターフェース<br/>(Home / Feed、Agent UI、ウィジェット、音声、ミラー UI)"]
    TaskService["タスクサービス<br/>(単一キュー・統一ライフサイクル)"]
    Runtime["端末上エージェントランタイム<br/>(agy acp、タスクサービスが起動)"]
    Gateway["Gemini サブスクリプション<br/>(Antigravity CLI サインイン)"]
    CloudAPI["オンラインモデル API"]
    Android["Android システム層<br/>(Shell、Binder、Framework、VirtualDisplayHost、ハードウェア)"]
    SDK["CLI / SDK / ローカル拡張<br/>(12 メソッドのケイパビリティファサード)"]

    Surfaces --> TaskService
    TaskService --> Runtime
    Runtime --> Gateway --> CloudAPI
    Runtime --> Android
    SDK --> Android
```

すべての操作入口は単一のタスクサービスとライフサイクルを共有します。端末上のランタイムは Google Antigravity CLI（`agy acp`）で、タスクサービスが起動し、ユーザー自身の Gemini サブスクリプションでオンラインモデルに接続（要ネットワーク）し、Android システムツール・仮想ディスプレイ・ハードウェアを直接呼び出します。詳細は [ARCHITECTURE.md](ARCHITECTURE.md)（英語）を参照してください。

---

## ドキュメント

| 内容 | リンク |
| --- | --- |
| ガイド・インストール・API リファレンス | [docs.taku.ai/os](https://docs.taku.ai/os/)（英語） |
| デバイス別の対応状況 | [docs.taku.ai/os/capabilities/status](https://docs.taku.ai/os/capabilities/status/)（英語） · [docs/current-status.md](docs/current-status.md)（英語） |
| 実機デモと実装コード | [docs/cases.md](docs/cases.md)（英語） · [docs.taku.ai/os/capabilities/cases](https://docs.taku.ai/os/capabilities/cases/)（英語） |
| Skill / MCP プラグインチュートリアル | [docs.taku.ai/os/extensions/first-plugin](https://docs.taku.ai/os/extensions/first-plugin/)（英語） |
| システム God Mode プラグインホスト | [docs/plugins/README.md](docs/plugins/README.md)（英語） |
| リポジトリ技術ドキュメント一覧 | [docs/README.md](docs/README.md)（英語） |
| エージェント開放アクセス契約 | [docs/agent-open-access.md](docs/agent-open-access.md)（英語） · [AGENTS.md](AGENTS.md)（英語） |
| アーキテクチャ・設計思想 | [ARCHITECTURE.md](ARCHITECTURE.md)（英語） · [PHILOSOPHY.md](PHILOSOPHY.md)（英語） |

---

## 開発とコントリビューション

[Getting Started Guide](docs/getting-started.md)（英語）で依存ツール（`Node.js 22+`、`Python 3.11+`、`JDK 17+`、`kotlinc`、`Android SDK 36`）を整え、検証テスト（`npm run verify`）や各コンポーネントのビルドを確認してください。

- [最初の変更を試す](docs/first-change.md)（英語）— 実機なしで SDK とプロトコルを体験できます。
- [プロジェクト構成](docs/project-structure.md)（英語）— `system/`、`core/`、`sdk/`、`adapters/`、`image/`、`tooling/` の配置を確認できます。
- [開発ガイド](docs/development.md)（英語）— 検証チェック・ツールチェーン・モジュール依存関係。
- [コントリビューションガイド](CONTRIBUTING.md)（英語）— PR 作成前にワークフローとテスト規約をご確認ください。
- [最初に取り組みやすいタスク](docs/contributing-first-tasks.md)（英語）— スコープが明確な入門タスク一覧。

---

## コミュニティとサポート

フィードバックや開発相談は以下からご参加ください：

- **[Discord](https://discord.gg/NYK47Ngucm)** — メンテナーや開発者との交流・デモ共有。
- **[GitHub Discussions](https://github.com/Taku-OS/taku-os/discussions)** — 設計相談・質問・アイデア提案。
- **[GitHub Issues](https://github.com/Taku-OS/taku-os/issues)** — バグ報告と機能リクエスト。

サポート窓口は [SUPPORT.md](SUPPORT.md)（英語）、脆弱性の非公開報告は [SECURITY.md](SECURITY.md)（英語）、行動指針は [行動規範](CODE_OF_CONDUCT.md)（英語）をご覧ください。

<details>
<summary>Star History</summary>

[![Star History Chart](https://api.star-history.com/svg?repos=Taku-OS/taku-os&type=Date)](https://www.star-history.com/#Taku-OS/taku-os&Date)

</details>

---

## ライセンス

Taku OS のオリジナルソースコードとドキュメントは [Apache-2.0](LICENSE) でライセンスされています。サードパーティコンポーネントのライセンスは [NOTICE](NOTICE) に記載しています。
