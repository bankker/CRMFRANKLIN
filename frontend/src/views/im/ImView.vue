<template>
  <div class="flex h-full">
    <!-- conversation list -->
    <aside class="w-72 flex-shrink-0 border-r border-[#ececec] overflow-y-auto">
      <div class="p-3 flex items-center justify-between">
        <span class="font-semibold">消息</span>
        <el-button size="small" @click="openContacts = true">发起聊天</el-button>
      </div>
      <div
        v-for="c in im.conversations"
        :key="c.id"
        class="px-3 py-2 cursor-pointer hover:bg-[#f9f9f9] flex items-center gap-2"
        :class="{ 'bg-[#f3f3f3]': c.id === im.activeConversationId }"
        @click="im.selectConversation(c.id)"
      >
        <el-badge :value="c.unreadCount" :hidden="!c.unreadCount" class="flex-shrink-0">
          <el-avatar :size="36" :src="c.peerAvatarUrl || undefined">{{ (c.peerName || '?').slice(0, 1) }}</el-avatar>
        </el-badge>
        <span v-if="im.presence[c.peerUserId]" class="w-2 h-2 rounded-full bg-green-500 flex-shrink-0" />
        <div class="min-w-0 flex-1">
          <div class="truncate text-sm font-medium">{{ c.peerName }}</div>
          <div class="truncate text-xs text-gray-400">{{ previewOf(c.lastMessage) }}</div>
        </div>
      </div>
    </aside>

    <!-- chat pane -->
    <section class="flex-1 flex flex-col min-w-0">
      <template v-if="im.activeConversationId">
        <div ref="scrollEl" class="flex-1 overflow-y-auto p-4 space-y-3">
          <div
            v-for="m in activeMessages"
            :key="m.id"
            class="flex flex-col"
            :class="m.senderId === myId ? 'items-end' : 'items-start'"
          >
            <div
              class="max-w-[70%] rounded-lg px-3 py-2 text-sm"
              :class="m.senderId === myId ? 'bg-[#d6e4ff]' : 'bg-[#f3f3f3]'"
            >
              <span v-if="m.status === 'recalled'" class="italic text-gray-400">该消息已撤回</span>
              <template v-else-if="m.contentType === 'image'">
                <img :src="m.attachmentUrl || ''" class="max-w-[240px] rounded" />
              </template>
              <template v-else-if="m.contentType === 'file'">
                <a :href="m.attachmentUrl || ''" target="_blank" class="underline">{{ m.attachmentName }}</a>
              </template>
              <span v-else>{{ m.content }}</span>
            </div>
            <button
              v-if="m.senderId === myId && m.status === 'normal' && canRecall(m)"
              class="text-xs text-gray-400 mt-0.5"
              @click="im.recall(im.activeConversationId!, m.id)"
            >
              撤回
            </button>
          </div>
        </div>
        <div class="border-t border-[#ececec] p-3 flex items-center gap-2">
          <el-upload :show-file-list="false" :http-request="doUpload">
            <el-button circle>
              <span class="material-symbols-outlined text-[18px] leading-none">attach_file</span>
            </el-button>
          </el-upload>
          <el-input v-model="draft" placeholder="输入消息，回车发送" @keyup.enter="onSend" />
          <el-button type="primary" :disabled="!draft.trim()" @click="onSend">发送</el-button>
        </div>
      </template>
      <div v-else class="flex-1 flex items-center justify-center text-gray-400">选择一个会话开始聊天</div>
    </section>

    <!-- contacts picker -->
    <el-dialog v-model="openContacts" title="发起聊天" width="420px" @open="im.refreshContacts()">
      <el-input v-model="contactKeyword" placeholder="搜索同事" @input="im.refreshContacts(contactKeyword)" class="mb-2" />
      <div class="max-h-80 overflow-y-auto">
        <div
          v-for="ct in im.contacts"
          :key="ct.userId"
          class="px-2 py-2 flex items-center gap-2 cursor-pointer hover:bg-[#f9f9f9]"
          @click="startChat(ct.userId)"
        >
          <el-avatar :size="32" :src="ct.avatarUrl || undefined">{{ ct.name.slice(0, 1) }}</el-avatar>
          <span class="text-sm">{{ ct.name }}</span>
          <span v-if="ct.online" class="w-2 h-2 rounded-full bg-green-500" />
          <span class="ml-auto text-xs text-gray-400">{{ ct.deptName }}</span>
        </div>
      </div>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, onMounted, watch, nextTick } from 'vue'
import { useRoute } from 'vue-router'
import { useImStore } from '@/stores/im'
import { useUserStore } from '@/stores/user'
import { post } from '@/utils/request'
import type { ImMessage } from '@/api/im'
import type { UploadRequestOptions } from 'element-plus'

const im = useImStore()
const route = useRoute()
const userStore = useUserStore()
const myId = computed(() => String(userStore.userId ?? ''))

const draft = ref('')
const openContacts = ref(false)
const contactKeyword = ref('')
const scrollEl = ref<HTMLElement | null>(null)

const activeMessages = computed<ImMessage[]>(() =>
  im.activeConversationId ? im.messagesByConv[im.activeConversationId] || [] : []
)

function previewOf(m?: ImMessage | null) {
  if (!m) return ''
  if (m.status === 'recalled') return '该消息已撤回'
  return m.contentType === 'text' ? (m.content || '') : '[附件]'
}

function canRecall(m: ImMessage) {
  return Date.now() - new Date(m.createTime).getTime() < 2 * 60 * 1000
}

async function onSend() {
  const text = draft.value.trim()
  if (!text || !im.activeConversationId) return
  draft.value = ''
  await im.send({ conversationId: im.activeConversationId, contentType: 'text', content: text })
}

async function startChat(userId: string) {
  openContacts.value = false
  await im.openConversationWith(userId)
}

// Presigned upload: POST /file/presigned-upload with JSON { fileName, contentType }
// Response: { objectKey, accessUrl, ... }
async function doUpload(opt: UploadRequestOptions) {
  // Capture the target conversation up front: the user may switch chats during the
  // (slow) upload, and we must not send the attachment to a different conversation.
  const convId = im.activeConversationId
  if (!convId) return
  const file = opt.file as File
  // Step 1: get presigned upload URL
  const presignedRes = await post<{ objectKey: string; accessUrl: string; uploadUrl: string; method: string }>(
    '/file/presigned-upload',
    { fileName: file.name, contentType: file.type || 'application/octet-stream' }
  )
  // Step 2: PUT the file directly to MinIO using the presigned URL
  await fetch(presignedRes.uploadUrl, {
    method: presignedRes.method || 'PUT',
    body: file,
    headers: { 'Content-Type': file.type || 'application/octet-stream' },
  })
  // Step 3: send message referencing the stored object key
  const isImage = file.type.startsWith('image/')
  await im.send({
    conversationId: convId,
    contentType: isImage ? 'image' : 'file',
    attachmentName: file.name,
    attachmentPath: presignedRes.objectKey,
    attachmentSize: file.size,
    attachmentMime: file.type,
  })
}

watch(
  activeMessages,
  async () => {
    await nextTick()
    if (scrollEl.value) scrollEl.value.scrollTop = scrollEl.value.scrollHeight
  },
  { deep: true }
)

onMounted(async () => {
  im.ensureNotificationPermission()
  im.connect()
  await im.refreshConversations()
  const peer = route.query.peer as string | undefined
  if (peer) await im.openConversationWith(peer)
})
</script>
