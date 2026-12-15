import { StarFilledIcon, StarIcon } from '@/components/icons/Transport';
import { useBitChordLike } from '@/biblioteca/api';
import { useLikeStatus, useSetLiked, useSignedIn } from '@/data/music/queries';

interface FavoriteButtonProps {
  videoId: string | null;
  className?: string;
  size?: number;
}

/**
 * Apple's Favorite star, backed by YouTube Music's like (a liked song joins
 * Liked Music). Only shown signed in; the state is read from the track's
 * watch page, as YouTube's own player reads it.
 */
export function FavoriteButton({ videoId, className, size = 18 }: FavoriteButtonProps) {
  const signedIn = useSignedIn();
  // BitChord Audio: BitChord Likes count too (a file of Biblioteca, or a song liked on the phone).
  const bc = useBitChordLike(videoId);
  const ytId = bc.youTubeId;
  const status = useLikeStatus(signedIn ? ytId : null);
  const setLiked = useSetLiked();
  if (!videoId || (!signedIn && !bc.available)) return null;
  const liked = bc.liked || status.data === 'LIKE';
  return (
    <button
      className={className}
      aria-label={liked ? 'Unfavorite' : 'Favorite'}
      aria-pressed={liked}
      disabled={!!ytId && signedIn && status.isPending && !bc.available}
      onClick={(event) => {
        event.stopPropagation();
        if (bc.available) void bc.set(!liked);
        if (signedIn && ytId) setLiked.mutate({ videoId: ytId, liked: !liked });
      }}
    >
      {liked ? <StarFilledIcon size={size} /> : <StarIcon size={size} />}
    </button>
  );
}
