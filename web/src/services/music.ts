import request, { http } from './request'
import api from './api'
import type { MusicLibraryResp, MusicOnlineSearchResp, OnlineSong, SongInfo } from '@/types/music'

/** 获取本地曲库与歌单 */
export function getMusicLibrary() {
  return http.get<MusicLibraryResp>(api.music.root)
}

/** 上传 mp3 或 lrc 文件（后端按扩展名校验） */
export function uploadMusicFile(file: File) {
  const formData = new FormData()
  formData.append('file', file)
  return http.postMultipart<string>(api.music.root, formData, { timeout: 180000 })
}

/** 给已有歌曲上传/替换歌词 */
export function uploadMusicLyric(songFileName: string, file: File) {
  const formData = new FormData()
  formData.append('name', songFileName)
  formData.append('file', file)
  return http.postMultipart<string>(api.music.lyric, formData)
}

/** 删除歌曲及其歌词 */
export function deleteMusic(songFileName: string) {
  return http.delete(api.music.root, { name: songFileName })
}

/** 保存歌单顺序 */
export function saveMusicPlaylist(songs: string[]) {
  return http.put<string[]>(api.music.playlist, { songs })
}

/** 在线搜索（在线源未配置时返回 enabled=false） */
export function searchOnlineMusic(keyword: string) {
  return http.get<MusicOnlineSearchResp>(api.music.onlineSearch, { keyword })
}

/** 按搜索结果下载入库（可能耗时较长，单独放宽超时） */
export function downloadOnlineMusic(song: OnlineSong) {
  return http.post<SongInfo>(api.music.onlineDownload, song, { timeout: 180000 })
}

/** 拉取歌曲音频用于页面试听；需要带登录态，所以走 blob 而不是直接给 audio.src */
export async function fetchMusicAudio(songFileName: string): Promise<Blob> {
  const response = await request.get(api.music.stream, {
    params: { name: songFileName },
    responseType: 'blob',
  })
  return (response as unknown as { data: Blob }).data
}
