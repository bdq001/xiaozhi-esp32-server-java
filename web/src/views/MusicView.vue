<template>
  <div class="music-container">
    <a-tabs v-model:activeKey="activeTab">
      <!-- 本地曲库 -->
      <a-tab-pane key="local" :tab="t('music.localLibrary')">
        <a-card :bordered="false">
          <div class="toolbar">
            <a-upload
              :show-upload-list="false"
              :multiple="true"
              accept=".mp3"
              :before-upload="handleBeforeUploadSong"
            >
              <a-button type="primary" :loading="uploading">
                <template #icon><UploadOutlined /></template>
                {{ t('music.uploadSong') }}
              </a-button>
            </a-upload>
            <a-button :loading="loading" @click="loadLibrary">
              <template #icon><ReloadOutlined /></template>
              {{ t('common.refresh') }}
            </a-button>
            <span class="toolbar-tip">{{ t('music.uploadTip') }}</span>
          </div>

          <div v-if="previewUrl" class="preview-bar">
            <PlayCircleOutlined />
            <span class="preview-title">{{ previewTitle }}</span>
            <audio
              ref="audioEl"
              :src="previewUrl"
              controls
              autoplay
              class="preview-audio"
              @ended="stopPreview"
            />
            <a-button size="small" @click="stopPreview">{{ t('music.stopPreview') }}</a-button>
          </div>

          <a-table
            :columns="songColumns"
            :data-source="songs"
            :loading="loading"
            :pagination="false"
            row-key="fileName"
            :scroll="{ x: 960 }"
          >
            <template #emptyText>
              <a-empty :description="t('music.emptyLibrary')" />
            </template>
            <template #bodyCell="{ column, record }">
              <template v-if="column.key === 'artist'">
                {{ record.artist || '-' }}
              </template>
              <template v-else-if="column.key === 'sizeBytes'">
                {{ formatSize(record.sizeBytes) }}
              </template>
              <template v-else-if="column.key === 'hasLyrics'">
                <a-tag v-if="record.hasLyrics" color="green">{{ t('music.yes') }}</a-tag>
                <span v-else>-</span>
              </template>
              <template v-else-if="column.key === 'inPlaylist'">
                <a-tag v-if="playlist.includes(record.fileName)" color="blue">{{ t('music.yes') }}</a-tag>
                <span v-else>-</span>
              </template>
              <template v-else-if="column.key === 'actions'">
                <a-space :size="4" wrap>
                  <a-button
                    size="small"
                    :loading="previewLoading === record.fileName"
                    :disabled="!record.fileName"
                    @click="handlePreview(record)"
                  >
                    <template #icon><PlayCircleOutlined /></template>
                    {{ t('music.preview') }}
                  </a-button>
                  <a-upload
                    :show-upload-list="false"
                    accept=".lrc"
                    :before-upload="lyricUploadHandler(record)"
                  >
                    <a-button size="small">
                      {{ record.hasLyrics ? t('music.replaceLyric') : t('music.uploadLyric') }}
                    </a-button>
                  </a-upload>
                  <a-button
                    size="small"
                    :disabled="playlist.includes(record.fileName)"
                    @click="addToPlaylist(record)"
                  >
                    <template #icon><PlusOutlined /></template>
                    {{ playlist.includes(record.fileName) ? t('music.inPlaylist') : t('music.addToPlaylist') }}
                  </a-button>
                  <a-button size="small" danger @click="handleDelete(record)">
                    <template #icon><DeleteOutlined /></template>
                    {{ t('music.deleteSong') }}
                  </a-button>
                </a-space>
              </template>
            </template>
          </a-table>
        </a-card>

        <!-- 播放列表（默认队列顺序） -->
        <a-card :title="t('music.playlistTitle')" :bordered="false" style="margin-top: 16px">
          <template #extra>
            <a-space>
              <a-tag v-if="playlistDirty" color="orange">{{ t('music.playlistDirty') }}</a-tag>
              <a-button
                type="primary"
                :disabled="!playlistDirty"
                :loading="savingPlaylist"
                @click="handleSavePlaylist"
              >
                {{ t('music.savePlaylist') }}
              </a-button>
            </a-space>
          </template>
          <a-empty v-if="playlistItems.length === 0" :description="t('music.playlistEmpty')" />
          <div v-else>
            <div v-for="item in playlistItems" :key="item.fileName" class="playlist-row">
              <span class="playlist-index">{{ item.index + 1 }}</span>
              <span class="playlist-name">
                {{ item.title }}
                <span v-if="item.artist" class="playlist-artist"> - {{ item.artist }}</span>
              </span>
              <a-button size="small" :disabled="item.index === 0" @click="movePlaylistItem(item.index, -1)">
                {{ t('music.moveUp') }}
              </a-button>
              <a-button
                size="small"
                :disabled="item.index === playlistItems.length - 1"
                @click="movePlaylistItem(item.index, 1)"
              >
                {{ t('music.moveDown') }}
              </a-button>
              <a-button size="small" danger @click="removePlaylistItem(item.index)">
                {{ t('music.remove') }}
              </a-button>
            </div>
          </div>
        </a-card>
      </a-tab-pane>

      <!-- 在线搜索 -->
      <a-tab-pane key="online" :tab="t('music.onlineSearch')">
        <a-card :bordered="false">
          <a-alert
            v-if="!onlineEnabled"
            type="info"
            show-icon
            :message="t('music.onlineNotConfigured')"
            style="margin-bottom: 16px"
          />
          <div class="toolbar">
            <a-input-search
              v-model:value="onlineKeyword"
              :placeholder="t('music.onlineKeywordPlaceholder')"
              :loading="onlineSearching"
              :disabled="!onlineEnabled"
              enter-button
              style="max-width: 480px"
              @search="handleOnlineSearch"
            />
          </div>
          <a-table
            v-if="onlineEnabled"
            :columns="onlineColumns"
            :data-source="onlineResults"
            :loading="onlineSearching"
            :pagination="false"
            row-key="id"
          >
            <template #emptyText>
              <a-empty :description="t('music.onlineSearchEmpty')" />
            </template>
            <template #bodyCell="{ column, record }">
              <template v-if="column.key === 'artist'">
                {{ record.artist || '-' }}
              </template>
              <template v-else-if="column.key === 'album'">
                {{ record.album || '-' }}
              </template>
              <template v-else-if="column.key === 'durationMs'">
                {{ formatDuration(record.durationMs) }}
              </template>
              <template v-else-if="column.key === 'actions'">
                <a-button
                  size="small"
                  type="primary"
                  :loading="downloadingId === record.id"
                  :disabled="downloadedIds.includes(record.id)"
                  @click="handleDownload(record)"
                >
                  {{ downloadedIds.includes(record.id) ? t('music.downloaded') : t('music.download') }}
                </a-button>
              </template>
            </template>
          </a-table>
        </a-card>
      </a-tab-pane>
    </a-tabs>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { message, Modal } from 'ant-design-vue'
import {
  DeleteOutlined,
  PlayCircleOutlined,
  PlusOutlined,
  ReloadOutlined,
  UploadOutlined,
} from '@ant-design/icons-vue'
import type { OnlineSong, SongInfo } from '@/types/music'
import {
  deleteMusic,
  downloadOnlineMusic,
  fetchMusicAudio,
  getMusicLibrary,
  saveMusicPlaylist,
  searchOnlineMusic,
  uploadMusicFile,
  uploadMusicLyric,
} from '@/services/music'

const { t } = useI18n()

const activeTab = ref('local')

// ---------- 本地曲库 ----------
const loading = ref(false)
const songs = ref<SongInfo[]>([])
const playlist = ref<string[]>([])
const savedPlaylist = ref<string[]>([])
const onlineEnabled = ref(false)
const uploadingCount = ref(0)
const uploading = computed(() => uploadingCount.value > 0)
const savingPlaylist = ref(false)
const playlistDirty = computed(() => playlist.value.join('\n') !== savedPlaylist.value.join('\n'))

const songMap = computed(() => {
  const map = new Map<string, SongInfo>()
  songs.value.forEach(song => map.set(song.fileName, song))
  return map
})

const playlistItems = computed(() =>
  playlist.value.map((fileName, index) => {
    const song = songMap.value.get(fileName)
    return {
      index,
      fileName,
      title: song?.title ?? fileName,
      artist: song?.artist ?? '',
    }
  })
)

const songColumns = computed(() => [
  { title: t('music.columnTitle'), dataIndex: 'title', key: 'title', ellipsis: true },
  { title: t('music.columnArtist'), key: 'artist', width: 150, ellipsis: true },
  { title: t('music.columnSize'), key: 'sizeBytes', width: 100 },
  { title: t('music.columnLyric'), key: 'hasLyrics', width: 80 },
  { title: t('music.columnPlaylist'), key: 'inPlaylist', width: 80 },
  { title: t('music.columnActions'), key: 'actions', width: 400 },
])

async function loadLibrary() {
  loading.value = true
  try {
    const res = await getMusicLibrary()
    songs.value = res.data?.songs ?? []
    playlist.value = [...(res.data?.playlist ?? [])]
    savedPlaylist.value = [...playlist.value]
    onlineEnabled.value = res.data?.onlineEnabled ?? false
  } catch {
    // 请求拦截器已提示错误
  } finally {
    loading.value = false
  }
}

function handleBeforeUploadSong(file: File) {
  void uploadSongFile(file)
  return false
}

async function uploadSongFile(file: File) {
  uploadingCount.value++
  try {
    const res = await uploadMusicFile(file)
    message.success(t('music.uploadSuccess', { name: res.data || file.name }))
    await loadLibrary()
  } catch {
    // 请求拦截器已提示错误，失败后继续其余文件
  } finally {
    uploadingCount.value--
  }
}

function lyricUploadHandler(song: SongInfo) {
  return (file: unknown) => handleBeforeUploadLyric(song, file)
}

function handleBeforeUploadLyric(song: SongInfo, file: unknown) {
  void uploadLyricFile(song, file as File)
  return false
}

async function uploadLyricFile(song: SongInfo, file: File) {
  try {
    await uploadMusicLyric(song.fileName, file)
    message.success(t('music.lyricUploadSuccess'))
    await loadLibrary()
  } catch {
    // 请求拦截器已提示错误
  }
}

function handleDelete(record: SongInfo) {
  Modal.confirm({
    title: t('music.deleteConfirmTitle'),
    content: t('music.deleteConfirmContent', { name: record.title }),
    okText: t('common.confirm'),
    cancelText: t('common.cancel'),
    okType: 'danger',
    onOk: async () => {
      await deleteMusic(record.fileName)
      message.success(t('music.deleteSuccess'))
      if (previewing.value === record.fileName) {
        stopPreview()
      }
      await loadLibrary()
    },
  })
}

// ---------- 试听 ----------
const previewUrl = ref('')
const previewTitle = ref('')
const previewing = ref('')
const previewLoading = ref('')
const audioEl = ref<HTMLAudioElement | null>(null)

async function handlePreview(record: SongInfo) {
  stopPreview()
  previewLoading.value = record.fileName
  try {
    const blob = await fetchMusicAudio(record.fileName)
    previewUrl.value = URL.createObjectURL(blob)
    previewTitle.value = record.title
    previewing.value = record.fileName
  } catch {
    message.error(t('music.previewFailed'))
  } finally {
    previewLoading.value = ''
  }
}

function stopPreview() {
  if (previewUrl.value) {
    URL.revokeObjectURL(previewUrl.value)
  }
  previewUrl.value = ''
  previewTitle.value = ''
  previewing.value = ''
}

// ---------- 歌单 ----------
function addToPlaylist(record: SongInfo) {
  if (!playlist.value.includes(record.fileName)) {
    playlist.value.push(record.fileName)
  }
}

function movePlaylistItem(index: number, delta: number) {
  const target = index + delta
  if (target < 0 || target >= playlist.value.length) {
    return
  }
  const next = [...playlist.value]
  const [item] = next.splice(index, 1)
  if (item === undefined) {
    return
  }
  next.splice(target, 0, item)
  playlist.value = next
}

function removePlaylistItem(index: number) {
  playlist.value = playlist.value.filter((_, i) => i !== index)
}

async function handleSavePlaylist() {
  savingPlaylist.value = true
  try {
    const res = await saveMusicPlaylist(playlist.value)
    const saved = res.data ?? []
    playlist.value = [...saved]
    savedPlaylist.value = [...saved]
    message.success(t('music.playlistSaved'))
    await loadLibrary()
  } catch {
    // 请求拦截器已提示错误
  } finally {
    savingPlaylist.value = false
  }
}

// ---------- 在线搜索 ----------
const onlineKeyword = ref('')
const onlineSearching = ref(false)
const onlineResults = ref<OnlineSong[]>([])
const downloadingId = ref('')
const downloadedIds = ref<string[]>([])

const onlineColumns = computed(() => [
  { title: t('music.onlineColumnTitle'), dataIndex: 'title', key: 'title', ellipsis: true },
  { title: t('music.onlineColumnArtist'), key: 'artist', width: 180, ellipsis: true },
  { title: t('music.onlineColumnAlbum'), key: 'album', width: 180, ellipsis: true },
  { title: t('music.onlineColumnDuration'), key: 'durationMs', width: 90 },
  { title: t('music.columnActions'), key: 'actions', width: 140 },
])

async function handleOnlineSearch() {
  const keyword = onlineKeyword.value.trim()
  if (!keyword) {
    return
  }
  onlineSearching.value = true
  try {
    const res = await searchOnlineMusic(keyword)
    onlineEnabled.value = res.data?.enabled ?? false
    onlineResults.value = res.data?.items ?? []
    if (onlineEnabled.value && onlineResults.value.length === 0) {
      message.info(t('music.onlineSearchEmpty'))
    }
  } catch {
    onlineResults.value = []
  } finally {
    onlineSearching.value = false
  }
}

async function handleDownload(song: OnlineSong) {
  downloadingId.value = song.id
  try {
    const res = await downloadOnlineMusic(song)
    if (!downloadedIds.value.includes(song.id)) {
      downloadedIds.value = [...downloadedIds.value, song.id]
    }
    message.success(t('music.downloadSuccess', { name: res.data?.title ?? song.title }))
    await loadLibrary()
  } catch {
    // 请求拦截器已提示错误
  } finally {
    downloadingId.value = ''
  }
}

// ---------- 工具 ----------
function formatSize(bytes: number): string {
  if (!bytes || bytes <= 0) {
    return '0 B'
  }
  if (bytes < 1024 * 1024) {
    return `${Math.max(1, Math.round(bytes / 1024))} KB`
  }
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`
}

function formatDuration(ms: number): string {
  if (!ms || ms <= 0) {
    return '-'
  }
  const total = Math.floor(ms / 1000)
  const minutes = Math.floor(total / 60)
  const seconds = total % 60
  return `${minutes}:${String(seconds).padStart(2, '0')}`
}

onMounted(() => {
  void loadLibrary()
})

onBeforeUnmount(() => {
  stopPreview()
})
</script>

<style scoped>
.music-container {
  width: 100%;
}

.toolbar {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 16px;
  flex-wrap: wrap;
}

.toolbar-tip {
  color: var(--ant-color-text-tertiary, #999);
  font-size: 12px;
}

.preview-bar {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 10px 14px;
  margin-bottom: 16px;
  border-radius: 6px;
  background: var(--ant-color-fill-quaternary, #fafafa);
  flex-wrap: wrap;
}

.preview-title {
  font-weight: 500;
}

.preview-audio {
  height: 36px;
  max-width: 360px;
}

.playlist-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 0;
  border-bottom: 1px dashed var(--ant-color-border-secondary, #f0f0f0);
}

.playlist-row:last-child {
  border-bottom: none;
}

.playlist-index {
  width: 28px;
  color: var(--ant-color-text-tertiary, #999);
  text-align: right;
}

.playlist-name {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.playlist-artist {
  color: var(--ant-color-text-tertiary, #999);
}
</style>
