import { request } from './http/client';
import * as fx from '@/data/fixtures';
import type {
  Notice,
  ForumPost,
  Amenity,
  AmenityClass,
  Booking,
  DirectoryContact,
  SocietyContact,
  TodoItem,
} from '@/data/types';

/** Community reads: notices, forum, amenities, directory, society landing. */

export const community = {
  getNotices: () => request<Notice[]>('/notices', () => fx.notices),

  getForumPosts: () => request<ForumPost[]>('/forum/posts', () => fx.forumPosts),

  getAmenities: () => request<Amenity[]>('/amenities', () => fx.amenities),

  getAmenityClasses: () =>
    request<AmenityClass[]>('/amenities/classes', () => fx.amenityClasses),

  getBookings: () => request<Booking[]>('/amenities/bookings', () => fx.bookings),

  getDirectory: () => request<DirectoryContact[]>('/directory', () => fx.directory),

  getSocietyContacts: () =>
    request<SocietyContact[]>('/directory?kind=society', () => fx.societyContacts),

  getTodos: () => request<TodoItem[]>('/me/todos', () => fx.todos),
};
